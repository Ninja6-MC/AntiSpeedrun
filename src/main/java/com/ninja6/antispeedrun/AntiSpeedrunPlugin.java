package com.ninja6.antispeedrun;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import com.ninja6.antispeedrun.commands.AntiSpeedrunCommand;
import com.ninja6.antispeedrun.commands.JourneyBookCommand;
import com.ninja6.antispeedrun.commands.ProgressCommand;
import com.ninja6.antispeedrun.config.BukkitConfigSection;
import com.ninja6.antispeedrun.config.ConfigLoadException;
import com.ninja6.antispeedrun.config.ConfigSnapshotHolder;
import com.ninja6.antispeedrun.config.ConfigSource;
import com.ninja6.antispeedrun.config.ConfigVersionException;
import com.ninja6.antispeedrun.config.PluginConfig;
import com.ninja6.antispeedrun.config.UnenforceableGateException;
import com.ninja6.antispeedrun.gating.GateCollisionException;
import com.ninja6.antispeedrun.gating.ItemGateTable;
import com.ninja6.antispeedrun.gating.MaterialGates;
import com.ninja6.antispeedrun.listeners.AncientCityListener;
import com.ninja6.antispeedrun.listeners.AntiCheeseListener;
import com.ninja6.antispeedrun.listeners.BossCombatListener;
import com.ninja6.antispeedrun.listeners.EyeThrowListener;
import com.ninja6.antispeedrun.listeners.BrewingCreditListener;
import com.ninja6.antispeedrun.listeners.FurnaceLoaderListener;
import com.ninja6.antispeedrun.listeners.CustomItemGateListener;
import com.ninja6.antispeedrun.listeners.ItemProgressionListener;
import com.ninja6.antispeedrun.listeners.WitherCreditListener;
import com.ninja6.antispeedrun.listeners.DragonFightCreditListener;
import com.ninja6.antispeedrun.listeners.DragonRespawnOnEntry;
import com.ninja6.antispeedrun.listeners.ParticipantCooldown;
import com.ninja6.antispeedrun.storage.DimensionUnlock;
import com.ninja6.antispeedrun.listeners.ElytraCollectionListener;
import com.ninja6.antispeedrun.listeners.JourneyBookListener;
import com.ninja6.antispeedrun.listeners.NaturalTrimLootListener;
import com.ninja6.antispeedrun.listeners.OuterEndBoundaryListener;
import com.ninja6.antispeedrun.listeners.PersonalCreditListener;
import com.ninja6.antispeedrun.listeners.PotionProgressionListener;
import com.ninja6.antispeedrun.listeners.PlacedBlockListener;
import com.ninja6.antispeedrun.listeners.CustomBlockListener;
import com.ninja6.antispeedrun.listeners.PlayerIdleListener;
import com.ninja6.antispeedrun.listeners.ProgressionGateListener;
import com.ninja6.antispeedrun.listeners.RefusedArrivals;
import com.ninja6.antispeedrun.listeners.TemplateDuplicationListener;
import com.ninja6.antispeedrun.listeners.TrimSmithingListener;
import com.ninja6.antispeedrun.progression.BukkitAdvancementLookup;
import com.ninja6.antispeedrun.progression.CreditRefresh;
import com.ninja6.antispeedrun.progression.IdleReminderEngine;
import com.ninja6.antispeedrun.progression.PersonalCreditAdvancementLookup;
import com.ninja6.antispeedrun.progression.PlayerStateRegistry;
import com.ninja6.antispeedrun.progression.ProgressionListener;
import com.ninja6.antispeedrun.progression.ProgressionManager;
import com.ninja6.antispeedrun.progression.UnlockWatch;
import com.ninja6.antispeedrun.storage.BypassStore;
import com.ninja6.antispeedrun.storage.ConfigMigrator;
import com.ninja6.antispeedrun.storage.DimensionUnlockStore;
import com.ninja6.antispeedrun.storage.ExploredStructureStore;
import com.ninja6.antispeedrun.storage.JourneyBookStore;
import com.ninja6.antispeedrun.storage.BrewedEffectStore;
import com.ninja6.antispeedrun.storage.PersonalCreditStore;
import com.ninja6.antispeedrun.storage.DragonContributorStore;
import com.ninja6.antispeedrun.storage.RespawnCooldownStore;
import com.ninja6.antispeedrun.storage.PlacedBlockRegistry;
import com.ninja6.antispeedrun.storage.CustomBlockRegistry;
import com.ninja6.antispeedrun.storage.PlayerAnnouncedUnlockStore;
import com.ninja6.antispeedrun.storage.ReinforcedFightStore;
import com.ninja6.antispeedrun.storage.StateVersionException;
import com.ninja6.antispeedrun.storage.VersionedStateFile;
import com.ninja6.antispeedrun.storage.PortalLockStore;
import com.ninja6.antispeedrun.storage.ProfileApplier;
import com.ninja6.antispeedrun.storage.YamlStateFile;

/**
 * AntiSpeedrun - Unified anti-speedrun, dimension progression gates,
 * anti-cheese, and multi-dragon boss combat scaling for PaperMC &amp; Folia.
 *
 * <p>Configuration is read through {@link #configuration()}, which returns the live immutable
 * snapshot. Item gates capture {@link #itemGateSnapshot()} to retain its compiled table too.
 * Every handler reads its publication <strong>once</strong> per event; see {@code com.ninja6.antispeedrun.config} for the threading contract.
 */
public final class AntiSpeedrunPlugin extends JavaPlugin {

    /**
     * Volatile, not merely assigned once: this field is written on the enable thread and read from
     * every Folia region thread, and nothing else in this class establishes a happens-before edge
     * for it. The snapshot graph below the reference is safely published by the holder's own
     * volatile write, but that says nothing about the reference to the holder itself. It cannot be
     * {@code final} because {@code onEnable} is not a constructor, so {@code volatile} is the
     * remaining way to publish it safely — and this class is the pattern every listener added later
     * will copy.
     */
    private volatile ConfigSnapshotHolder configHolder;

    /**
     * Every per-player map in the plugin registers here, so {@code PlayerQuitEvent} clears all of
     * them in one call and a feature added later cannot forget to (finding R-08). Assigned in
     * {@code onEnable} and read from every region thread, hence {@code volatile} for the same
     * reason as {@link #configHolder}.
     */
    private volatile PlayerStateRegistry playerState;

    private volatile ProgressionManager progression;

    /**
     * Held rather than registered and discarded, because the {@link UnlockWatch} it owns has to be
     * reachable from {@link #primeOnlinePlayers}: priming records what a player already satisfies,
     * and the watch is what turns "still outstanding on a duration alone" into an armed task. A
     * player primed without being armed — one already online at {@code onEnable} after a hot
     * install, or every online player after an {@code /asr reload} that turns an advancement-driven
     * gate into a time-driven one — would otherwise wait for an unrelated join or advancement before
     * anything watched them. Volatile for the same reason as {@link #configHolder}.
     */
    private volatile ProgressionListener progressionListener;
    private volatile TemplateDuplicationListener templateDuplicationListener;

    /**
     * The idle reminder engine (#4). Held rather than registered and discarded for the same reason
     * {@link #progressionListener} is: {@link #primeOnlinePlayers} has to be able to arm it, and
     * {@code idle-reminder.enabled} is a key an {@code /asr reload} can flip in either direction
     * under a live session. Volatile for the same reason as {@link #configHolder}.
     */
    private volatile IdleReminderEngine idleReminders;

    /** Configuration and its derived gates, safely published together for in-flight item decisions. */
    public record ItemGateSnapshot(PluginConfig config, ItemGateTable<Material> gates) {
        public ItemGateSnapshot {
            java.util.Objects.requireNonNull(config, "config");
            java.util.Objects.requireNonNull(gates, "gates");
        }
    }

    private volatile ItemGateSnapshot itemGateSnapshot;

    /** Server-wide dimension unlocks, persisted to {@code state.yml}. Volatile for the usual reason. */
    private volatile DimensionUnlockStore dimensionUnlocks;

    /**
     * Temporary bypass grants, held in each player's persistent data container.
     *
     * <p>Read by {@code ProgressionGateListener} on every portal and cross-dimensional teleport, as
     * is {@link #dimensionUnlocks}. Both must therefore be assigned before that listener is
     * registered — the note lives on the fields as well as at the registration site because it is
     * the registration that moves during a refactor, not these.
     */
    private volatile BypassStore bypasses;

    /** Whether a player has already received the journey book, held in their container. */
    private volatile JourneyBookStore journeyBook;

    /** Player-placed credit-relevant blocks, held in each chunk's container (#212). */
    private volatile PlacedBlockRegistry placedBlocks;

    /** The personal-action credits each player has earned (#213), keyed by UUID. */
    private volatile PersonalCreditStore personalCredits;
    private volatile RespawnCooldownStore respawnCooldowns;
    private volatile BrewedEffectStore brewedEffects;

    /** Which trim structures each player has explored (#18, #221), keyed by UUID. */
    private volatile ExploredStructureStore exploredStructures;

    /** The credit-changed path (#216). Null before {@code onEnable} assigns it. */
    private volatile CreditRefresh creditRefresh;

    /** The dimension gate, kept for {@link #expectTeleport}. */
    private volatile ProgressionGateListener dimensionGate;

    /**
     * Serialises {@link #applyConfiguration()}. A private monitor rather than {@code synchronized}
     * on the method, because that would take the plugin instance's own monitor — and a
     * {@link JavaPlugin} is reachable from any other plugin on the server through
     * {@code Bukkit.getPluginManager().getPlugin(...)}, so a third party could hold it across an
     * arbitrary operation or take it in an order that deadlocks against a lock this plugin holds.
     * Nothing outside this class can touch this object. {@code ConfigSnapshotHolder}'s
     * {@code swapLock} and {@code ProfileApplier}'s {@code APPLY_LOCK} are the same shape.
     */
    private final Object configLock = new Object();

    @Override
    public void onEnable() {
        saveDefaultConfig();

        // Start on the shipped defaults so a file that cannot be parsed at all degrades to
        // known-good values instead of disabling the plugin; the reload below replaces them when
        // the file is valid, and refuses to start when the file describes gating this server could
        // not enforce. See ReloadOutcome for the whole of the startup policy.
        PluginConfig defaults = PluginConfig.defaults();
        this.configHolder = new ConfigSnapshotHolder(getLogger(), defaults);
        this.itemGateSnapshot = new ItemGateSnapshot(defaults, MaterialGates.empty());
        // Runs before anything else is built, so a startup doomed by the file does not
        // register listeners it is about to tear down. Progression does not exist yet at this
        // point, which is why applyConfiguration's refresh of it is null-guarded rather than
        // unconditional -- priming online players is done explicitly further down instead.
        ReloadOutcome outcome = applyConfiguration();
        if (outcome.stopsStartup()) {
            // Whether an outcome is survivable at startup is the enum's to say, not this method's,
            // so the #91 policy is one table rather than a set of arms that can drift apart.
            getLogger().severe(outcome.startupRefusal());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (outcome == ReloadOutcome.CONFIG_REJECTED) {
            // The file could not be turned into a document at all, so it describes no gating for
            // this plugin to fail to enforce. That is audit finding R-11's case and it keeps R-11's
            // answer: land on the shipped defaults rather than refuse to boot an operator's server
            // over a stray character.
            getLogger().warning(
                    "Running on the shipped default configuration until config.yml loads.");
            // The rejected-reload path logs why the file failed, but nothing has yet said what the
            // fallback actually leaves running -- notably that the defaults gate no items at all,
            // which is what the empty table this field starts on already expresses.
            configHolder.logWarnings(configHolder.get().warnings());
        }

        // The plugin-written state files (#194), stamped with state-version before any store reads
        // them. Every file is checked before any is stamped, so one from a newer build stops
        // startup with all of them untouched, as a newer config.yml does above, and before anything
        // is registered.
        VersionedStateFile unlockFile = stateFile("state.yml");
        VersionedStateFile fightFile = stateFile("dragon-fights.yml");
        VersionedStateFile portalLockFile = stateFile("portal-locks.yml");
        VersionedStateFile exploredFile = stateFile("explored-structures.yml");
        VersionedStateFile brewedFile = stateFile("brewed-effects.yml");
        VersionedStateFile creditFile = stateFile("personal-credits.yml");
        VersionedStateFile contributorFile = stateFile("dragon-contributors.yml");
        VersionedStateFile cooldownFile = stateFile("respawn-cooldowns.yml");
        if (!migrateStateFiles(List.of(unlockFile, fightFile, portalLockFile, exploredFile, creditFile,
                brewedFile, contributorFile, cooldownFile))) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        // The personal credit record (#213), read synchronously before the lookup below answers
        // from it, so nothing earned in an earlier run reads as missing on the first gate check.
        this.personalCredits = new PersonalCreditStore(
                getLogger(),
                creditFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        if (!personalCredits.loadNow()) {
            getLogger().warning("Starting with no personal credits recorded. The unreadable file "
                    + "has been left in place and will be preserved under a .corrupt name before "
                    + "the next credit is written.");
        }

        // When each player last helped win a dragon fight (#272), for the respawn-on-entry cooldown.
        this.respawnCooldowns = new RespawnCooldownStore(
                getLogger(), cooldownFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        respawnCooldowns.loadNow();

        this.brewedEffects = new BrewedEffectStore(
                getLogger(), brewedFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        brewedEffects.loadNow();

        this.playerState = new PlayerStateRegistry();
        // The announced-milestone record lives in each player's PDC, so it needs nothing but this
        // plugin instance and can be built here, ahead of the file-backed stores below. Without it
        // a gate cleared by require-account-age-days while the player was offline is never
        // announced to them at all -- see ProgressionManager#announceUnlocksClearedWhileAway (#84).
        // Every gate reads advancements through this one lookup, so the personal-credit decorator
        // (#215) is the whole of the change to what the six possession-triggered keys mean.
        this.progression = new ProgressionManager(
                getLogger(),
                new PersonalCreditAdvancementLookup(new BukkitAdvancementLookup(getLogger()),
                        personalCredits, this::configuration),
                playerState,
                new PlayerAnnouncedUnlockStore(this));
        this.progressionListener = new ProgressionListener(this, progression);
        getServer().getPluginManager().registerEvents(progressionListener, this);
        // A recorded or revoked credit opens or closes a protected gate the way an advancement used
        // to (#216): the recorder, the furnace loader and /asr credit all refresh through this.
        this.creditRefresh = new CreditRefresh(CreditRefresh.bukkit(this),
                progression::invalidate, progressionListener::refreshUnlocks);

        // The idle reminder (#4). It needs nothing but progression and the live snapshot -- no store,
        // and no file -- so it is built here beside the listener that drives it rather than after the
        // persistence below. Its own listener does join and quit; players already online are armed by
        // primeOnlinePlayers further down, on the same task that primes them.
        this.idleReminders = new IdleReminderEngine(this, this::configuration, progression);
        getServer().getPluginManager().registerEvents(
                new PlayerIdleListener(this, idleReminders), this);

        // Durable state (#57). Writes go to the AsyncScheduler because file I/O must never sit on a
        // region thread; the read below is deliberately synchronous, since a store that filled in
        // asynchronously would answer "locked" for the first moments of the server's life.
        this.dimensionUnlocks = new DimensionUnlockStore(
                getLogger(),
                unlockFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        if (!dimensionUnlocks.loadNow()) {
            // Deliberately not fatal, and deliberately not silent. The store has already logged the
            // cause at SEVERE and has latched itself so the damaged file is moved aside rather than
            // overwritten by the next unlock; this line only makes the degraded state visible in the
            // startup banner, where an operator reading the log after a crash will actually see it.
            getLogger().warning("Starting with no dimension unlocks recorded. The unreadable state "
                    + "file has been left in place and will be preserved under a .corrupt name if a "
                    + "new unlock has to be written.");
        }
        this.bypasses = new BypassStore(this);
        this.journeyBook = new JourneyBookStore(this);

        // Registered here rather than beside ProgressionListener above, and the order is
        // load-bearing: the gate reads bypasses() and dimensionUnlocks() on every portal event, so
        // both stores have to exist before the first event can reach it. Registering it earlier
        // would open a window in which a player walking into a portal during startup NPEs the
        // handler -- narrow, but the kind of window that only ever fires in production.
        // An End arrival the gate returns must not open the reinforcement window (#209).
        RefusedArrivals refusedArrivals = new RefusedArrivals();
        this.dimensionGate = new ProgressionGateListener(this, refusedArrivals);
        getServer().getPluginManager().registerEvents(dimensionGate, this);

        // The item gate, registered here for the same reason and with one of its own: it reads
        // bypasses() on every pickup and every container click, and captures itemGateSnapshot(),
        // whose table is compiled by applyConfiguration() above. Both are in place by this line.
        getServer().getPluginManager().registerEvents(new ItemProgressionListener(this), this);
        getServer().getPluginManager().registerEvents(new CustomItemGateListener(this), this);

        // Which trim structures each player has explored (#18). Read before any trim lock exists,
        // so a Crafter whose owner is offline works from the first tick, and so the Ancient City,
        // which only this record proves (#221), is known to every lock at once.
        this.exploredStructures = new ExploredStructureStore(
                getLogger(),
                exploredFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        if (!exploredStructures.loadNow()) {
            getLogger().warning("Starting with no explored structures recorded. Crafters refuse gated "
                    + "templates until their owners are primed or next join, and Ancient City trims "
                    + "stay locked until each player next enters an Ancient City.");
        }
        // The trim smithing and wearing locks (#19): read bypasses() like the item gate.
        getServer().getPluginManager().registerEvents(new TrimSmithingListener(this, exploredStructures), this);
        // The Ancient City exploration record (#221).
        AncientCityListener ancientCities = new AncientCityListener(this, exploredStructures, getLogger());
        getServer().getPluginManager().registerEvents(ancientCities, this);

        // The early Eye of Ender rule (#7). After the stores for the same reason as the two gates
        // above: it reads bypasses() and dimensionUnlocks() on every refused throw.
        getServer().getPluginManager().registerEvents(new EyeThrowListener(this), this);
        // The single-hit boss damage cap (#24); off unless anti-cheese.cap-single-hit-boss-damage.
        getServer().getPluginManager().registerEvents(new AntiCheeseListener(this), this);
        getServer().getPluginManager().registerEvents(new OuterEndBoundaryListener(this), this);

        // The dragon reinforcement window (#37) and single-battle reconciliation (#56). The record of
        // reinforced fights is read synchronously before the listener exists, for the reason the
        // unlock store is: a window must not open for a fight already reinforced in an earlier run.
        ReinforcedFightStore reinforcedFights = new ReinforcedFightStore(
                getLogger(),
                fightFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        if (!reinforcedFights.loadNow()) {
            getLogger().warning("Starting with no reinforced dragon fights recorded. Secondary "
                    + "dragons already in the End are still found when their chunks load.");
        }
        PortalLockStore portalLocks = new PortalLockStore(
                getLogger(),
                portalLockFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        portalLocks.loadNow();
        getServer().getPluginManager().registerEvents(
                new BossCombatListener(this, reinforcedFights, portalLocks, refusedArrivals,
                        new DragonRespawnOnEntry(this, this::configuration,
                                new ParticipantCooldown(respawnCooldowns, this::configuration),
                                (player, config) -> ProgressionGateListener.admits(
                                        this, player, config, DimensionUnlock.THE_END))), this);

        // The template duplication lock (#18), on the record loaded above.
        this.templateDuplicationListener = new TemplateDuplicationListener(this, exploredStructures);
        getServer().getPluginManager().registerEvents(templateDuplicationListener, this);
        // The natural loot lock (#198) shares that record for a looter another region owns.
        getServer().getPluginManager().registerEvents(
                new NaturalTrimLootListener(this, exploredStructures), this);

        // The placed-block registry (#212). Its state is the chunks' own containers, so it needs no
        // file and nothing to load; it records from the first placement on.
        this.placedBlocks = new PlacedBlockRegistry(this);
        getServer().getPluginManager().registerEvents(new PlacedBlockListener(placedBlocks), this);

        // The custom block record and its gates (#311). Like the placed-block registry, its state is
        // the chunks' own containers. The rules are read from the live configuration on every check.
        getServer().getPluginManager().registerEvents(new CustomBlockListener(
                new CustomBlockRegistry(this), () -> configuration().customGates()), this);

        // The personal credit recorder (#213). Always registered: what counts is the lookup's
        // decision, and loot credits carry their source so that decision can change at any time.
        // The store itself was loaded above, before the lookup that reads it.
        getServer().getPluginManager().registerEvents(
                new PersonalCreditListener(personalCredits, placedBlocks, creditRefresh), this);
        getServer().getPluginManager().registerEvents(
                new WitherCreditListener(this, personalCredits, creditRefresh), this);
        // The dragon-fight credit (#278): contributors are kept per End world until the fight is won.
        DragonContributorStore dragonContributors = new DragonContributorStore(
                getLogger(),
                contributorFile,
                write -> getServer().getAsyncScheduler().runNow(this, task -> write.run()));
        dragonContributors.loadNow();
        getServer().getPluginManager().registerEvents(new DragonFightCreditListener(
                this, dragonContributors, personalCredits, respawnCooldowns, creditRefresh), this);
        getServer().getPluginManager().registerEvents(new ElytraCollectionListener(this), this);
        // The furnace loader stamp and smelted-iron credit (#214), kept in each furnace's TileState.
        getServer().getPluginManager().registerEvents(
                new FurnaceLoaderListener(this, personalCredits, creditRefresh), this);
        getServer().getPluginManager().registerEvents(
                new BrewingCreditListener(this, brewedEffects), this);
        getServer().getPluginManager().registerEvents(
                new PotionProgressionListener(this, brewedEffects), this);

        AntiSpeedrunCommand admin = new AntiSpeedrunCommand(this);
        PluginCommand antispeedrun = getCommand("antispeedrun");
        if (antispeedrun == null) {
            // Only reachable if plugin.yml and this class disagree, which is a packaging fault
            // rather than a runtime condition -- but silently having no admin command at all is
            // exactly the kind of failure that is discovered weeks later by an operator.
            getLogger().severe("plugin.yml declares no \"antispeedrun\" command, so /asr is "
                    + "unavailable. This build is broken; reinstall the plugin jar.");
        } else {
            antispeedrun.setExecutor(admin);
            antispeedrun.setTabCompleter(admin);
        }

        // /progress (#3). The same executor is reachable as /asr progress, which AntiSpeedrunCommand
        // delegates rather than reimplements; this registers the standalone spelling, which is the
        // one config.yml's rejection messages and the idle reminder both tell players to type.
        ProgressCommand progress = new ProgressCommand(this);
        PluginCommand progressCommand = getCommand("progress");
        if (progressCommand == null) {
            getLogger().severe("plugin.yml declares no \"progress\" command, so /progress is "
                    + "unavailable. This build is broken; reinstall the plugin jar.");
        } else {
            progressCommand.setExecutor(progress);
            progressCommand.setTabCompleter(progress);
        }

        // /journeybook (#5), reachable as /asr book the same way, and the first-join delivery. After
        // the stores: both read journeyBook() on every delivery.
        JourneyBookCommand book = new JourneyBookCommand(this);
        getServer().getPluginManager().registerEvents(new JourneyBookListener(this, book), this);
        PluginCommand bookCommand = getCommand("journeybook");
        if (bookCommand == null) {
            getLogger().severe("plugin.yml declares no \"journeybook\" command, so /journeybook is "
                    + "unavailable. This build is broken; reinstall the plugin jar.");
        } else {
            bookCommand.setExecutor(book);
            bookCommand.setTabCompleter(book);
        }

        // Players already online -- a hot install, or a /reload -- never fire PlayerJoinEvent for
        // this listener, so without priming here their first advancement would announce every gate
        // they had already cleared.
        primeOnlinePlayers(configuration());
        // The same players have no join event to start the Ancient City watch either. Once only:
        // primeOnlinePlayers also runs on every reload, and a second watch would double the work.
        for (Player player : getServer().getOnlinePlayers()) {
            ancientCities.track(player);
        }

        getLogger().info("AntiSpeedrun enabled successfully.");
    }

    @Override
    public void onDisable() {
        // Handlers are unregistered by the server before this runs, so nothing can repopulate the
        // maps; clearing them keeps a /reload cycle from leaving the previous run's entries behind.
        if (playerState != null) {
            playerState.forgetAll();
        }
        getLogger().info("AntiSpeedrun disabled.");
    }

    /**
     * The progression service. Gates, commands and the progress card all evaluate through it.
     *
     * <p><strong>Null before {@code onEnable} has assigned it.</strong> The field is
     * {@code volatile}, so once assigned it is visible to every region thread — but the assignment
     * happens partway through {@code onEnable}, and this accessor cannot distinguish "not yet
     * assigned" from "assigned to null". Callers do not need to null-check, because there is no
     * legal way for one of them to run inside that window: listeners are registered after this
     * field is set, commands are registered after that, and the scheduler holds nothing until the
     * plugin is enabled. The window is real but unreachable, and it is documented here rather than
     * guarded so that a caller who does see null knows it means their caller is running too early —
     * a listener registered by hand in a constructor, say — and not that progression is optional.
     * The same applies to {@link #playerState()} and {@link #dimensionUnlocks()}.
     */
    public ProgressionManager progression() {
        return progression;
    }

    /**
     * Server-wide dimension unlocks granted with {@code /asr unlock}, and the persisted record of
     * them (#57).
     *
     * <p>An unlock here is an <em>override</em>: the dimension listeners (#34, #35) admit everyone
     * when {@code isUnlocked} is true and otherwise fall through to the normal progression gate.
     * Reading it is a single volatile read and is legal from any thread.
     */
    public DimensionUnlockStore dimensionUnlocks() {
        return dimensionUnlocks;
    }

    /**
     * Temporary bypass grants handed out with {@code /asr bypass} (#57).
     *
     * <p>Separate from the {@code antispeedrun.bypass} permission, which is the standing exemption.
     * A gate should let a player through when either applies. Every method needs the player's own
     * region thread; see {@link BypassStore}.
     */
    public BypassStore bypasses() {
        return bypasses;
    }

    /**
     * Which credit-relevant blocks a player placed (#212), so mining them earns no credit. Every
     * method needs the region thread that owns the block; see {@link PlacedBlockRegistry}.
     */
    public PlacedBlockRegistry placedBlocks() {
        return placedBlocks;
    }

    /** Personal effect credits, keyed by player UUID and safe to read from any region. */
    public BrewedEffectStore brewedEffects() {
        return brewedEffects;
    }

    /**
     * The personal-action credits each player has earned (#213). Keyed by UUID; reading and
     * recording are legal from any thread, for online and offline players alike.
     */
    public PersonalCreditStore personalCredits() {
        return personalCredits;
    }

    /** When each player last helped win a dragon fight (#272). Any thread. */
    public RespawnCooldownStore respawnCooldowns() {
        return respawnCooldowns;
    }

    /**
     * Which trim structures each player has explored (#18, #221), the Ancient City's only proof.
     * Keyed by UUID; reading and recording are legal from any thread.
     */
    public ExploredStructureStore exploredStructures() {
        return exploredStructures;
    }

    /**
     * The one path a personal credit change takes to the player's gates (#216). Null before
     * {@code onEnable} has assigned it, on the same terms as {@link #progression()}.
     */
    public CreditRefresh creditRefresh() {
        return creditRefresh;
    }

    /**
     * Whether a player has already been given the Journey Guide Book (#57).
     *
     * <p>The replacement for {@code !player.hasPlayedBefore()}, which is false for everyone who
     * joined before the plugin was installed. Read and set by {@code JourneyBookCommand} (#5), on
     * the player's own region thread; see {@link JourneyBookStore}.
     */
    public JourneyBookStore journeyBook() {
        return journeyBook;
    }

    /**
     * For another plugin: says that {@code player} is about to be teleported into
     * {@code destination} on purpose, so the dimension gate does not return them (#135).
     *
     * <p>Needed on Folia only, where {@code teleportAsync} fires no {@code PlayerTeleportEvent}
     * and a deliberate teleport is otherwise indistinguishable from a transit nothing reported. Call
     * it immediately before the teleport; it covers that one arrival for a few seconds and nothing
     * else. See {@link ProgressionGateListener#expectTeleport}. Safe from any thread; does nothing
     * before this plugin has enabled.
     */
    public void expectTeleport(Player player, World destination) {
        ProgressionGateListener gate = dimensionGate;
        if (gate != null) {
            gate.expectTeleport(player, destination);
        }
    }

    /**
     * The registry every per-player map belongs to. Register here, get quit cleanup for free.
     *
     * <p>Null before {@code onEnable} assigns it, on the same terms as {@link #progression()}.
     * Registration itself is expected during {@code onEnable} and after this field is set; a map
     * name must be unique across the plugin, and {@link PlayerStateRegistry#register(String)}
     * throws rather than merging a duplicate.
     */
    public PlayerStateRegistry playerState() {
        return playerState;
    }

    /**
     * The idle reminder engine (#4), so {@code /asr inspect} can report how many polls are armed.
     *
     * <p>Null before {@code onEnable} has assigned it, on the same terms as {@link #progression()}.
     */
    public IdleReminderEngine idleReminders() {
        return idleReminders;
    }

    /**
     * The live configuration snapshot. Read once per event; never twice inside one decision.
     */
    public PluginConfig configuration() {
        return itemGateSnapshot.config();
    }

    /**
     * The holder itself, for the {@code /asr reload} dispatcher (#40).
     */
    public ConfigSnapshotHolder configHolder() {
        return configHolder;
    }

    /** Capture once per item decision and retain both members through eligibility and feedback. */
    public ItemGateSnapshot itemGateSnapshot() {
        return itemGateSnapshot;
    }

    /** The current table for diagnostics; item decisions capture {@link #itemGateSnapshot()} instead. */
    public ItemGateTable<Material> itemGates() {
        return itemGateSnapshot.gates();
    }

    /**
     * Re-reads {@code config.yml} and applies it, all or nothing: the snapshot, the item gate table
     * compiled from it, and the progression cache built against it.
     *
     * <p><strong>Never call this on a region thread.</strong> It opens {@code config.yml} and parses
     * it, which is blocking I/O; {@code onEnable} is the one exception, since no region is serving
     * yet. {@code /asr} calls it from the {@code AsyncScheduler} (#72).
     *
     * <p>Concurrent callers are serialised rather than tolerated: the whole read-compile-publish
     * sequence runs under {@link #configLock}, so the parse <em>is</em> inside the lock. That is
     * deliberate, because the thing being made atomic is the pairing of the snapshot with the gate
     * table compiled from it, and the parse is the first half of producing that pair. Holding a
     * lock across file I/O is only safe because nothing that ticks ever takes it: every caller is
     * either {@code onEnable}, which takes it uncontended, or the {@code AsyncScheduler}, where
     * blocking is legal. A region thread that called this would already be violating the paragraph
     * above.
     *
     * <p>The swap is still synchronous, so a caller that gets {@code true} back has already
     * published the new configuration rather than merely queued it. That is what lets
     * {@code /asr reload} report an outcome without hopping anywhere afterwards.
     *
     * @return {@code true} if the new snapshot and its compiled gates are live, {@code false} if
     *         either was rejected — in which case <em>nothing</em> was applied and the previous
     *         snapshot, table and progression cache all remain live together. Never disables the
     *         plugin: a reload always has a configuration to keep, so every failure is survivable
     *         here. Only the startup path in {@link #onEnable()} disables, and only for the
     *         outcomes {@link ReloadOutcome#stopsStartup()} names.
     */
    public boolean reloadConfiguration() {
        ReloadOutcome outcome = applyConfiguration();
        if (outcome.stopsStartup()) {
            // Survivable here and only here. The running configuration is now the newer of the two
            // in the sense that matters: it is the one that works, and the file on disk would not
            // get this server up again. Without this line the refusal is silent until the next
            // restart, which may be weeks away and will not be connected to this reload.
            getLogger().warning("config.yml on disk is now in a state AntiSpeedrun refuses to "
                    + "START on, so this server is running a configuration that would not survive "
                    + "a restart: the next start would disable the plugin rather than reach the "
                    + "state it is in now. Fix config.yml before the next restart, not after it.");
        }
        return outcome == ReloadOutcome.APPLIED;
    }

    /**
     * Why a reload attempt ended the way it did. Every failure is identical on {@code /asr reload}
     * — nothing is published and the configuration already running stays live — so the distinctions
     * exist for the startup path alone.
     *
     * <p><strong>The startup policy, in one sentence:</strong> the plugin refuses to start when
     * {@code config.yml} describes gating it could not enforce, and falls back to
     * {@link PluginConfig#defaults()} only when the file describes no gating at all. #91 settled
     * that, reconciling audit finding R-11 (a malformed file must not stop an operator's server)
     * with #83's fail-closed rule (a requirement that cannot be enforced is not a requirement).
     * They are compatible once "malformed" is read as narrowly as it deserves to be: a file that
     * will not parse says nothing, and the defaults are a coherent configuration to land on; a file
     * that parses and then names an unresolvable advancement says something this server will not
     * do, and landing on defaults that declare no item tiers would turn all item gating off over
     * one typo — the armed-but-permissive outcome both decisions were written to prevent.
     */
    enum ReloadOutcome {
        /** The new snapshot and the gates compiled from it are both live. */
        APPLIED(null),
        /**
         * {@code config.yml} could not be parsed into a document; nothing changed. Never fatal —
         * this is the arm that keeps R-11's landing zone.
         */
        CONFIG_REJECTED(null),
        /**
         * The file parsed but named a gate this server could not enforce — an unresolvable
         * advancement key, or a requirement list that emptied itself. Fatal at startup.
         */
        GATE_UNENFORCEABLE("AntiSpeedrun will not start while config.yml names an advancement this "
                + "server cannot resolve. The rejected key is named in the error above. Starting "
                + "on the shipped defaults instead would turn item gating off entirely, which is "
                + "worse than not starting. Fix config.yml and restart."),
        /** The file parsed but its tiers collide; nothing changed. Fatal at startup. */
        GATES_REJECTED("AntiSpeedrun will not start while item-progression.gated-items contains an "
                + "unresolvable tier collision. Fix config.yml and restart."),
        /**
         * The file parsed but the item gate table could not be built from it, for a reason that
         * was not a tier collision; nothing changed. Fatal at startup, for the same reason a
         * collision is: the file described gating and this server could not produce it.
         */
        GATES_UNBUILDABLE("AntiSpeedrun will not start: config.yml parsed, but the item gate table "
                + "could not be built from it. The failure is logged above. The file describes "
                + "gating, so starting on the shipped defaults instead would turn item gating off "
                + "across the whole server while every gate still reported itself armed. Fix "
                + "config.yml and restart."),
        /**
         * {@code config.yml} declares a {@code config-version} this build cannot read, usually
         * because a newer version wrote it. Fatal at startup: the file may describe gating this
         * build cannot enforce, so the defaults are not a safe place to land. The file is not
         * touched.
         */
        CONFIG_VERSION_UNSUPPORTED("AntiSpeedrun will not start: config.yml has a config-version this "
                + "build cannot read, so it was probably written by a newer version. The file has not "
                + "been changed. Install the version that wrote it, or restore an older config.yml "
                + "from plugins/AntiSpeedrun/backups/, and restart.");

        private final String startupRefusal;

        ReloadOutcome(String startupRefusal) {
            this.startupRefusal = startupRefusal;
        }

        /**
         * Whether {@code onEnable} must disable the plugin rather than keep running on
         * {@link PluginConfig#defaults()}. Exactly the outcomes that carry a refusal message.
         */
        boolean stopsStartup() {
            return startupRefusal != null;
        }

        /**
         * What to tell the operator before disabling. The line says what will not start and why
         * the alternative is worse, because the {@code SEVERE} naming the offending key is logged
         * separately and an operator may well read only one of the two.
         *
         * @throws IllegalStateException if this outcome does not stop startup
         */
        String startupRefusal() {
            if (startupRefusal == null) {
                throw new IllegalStateException(this + " does not stop startup");
            }
            return startupRefusal;
        }
    }

    /**
     * Classifies a reload that published nothing.
     *
     * <p>Separated from {@link #applyConfiguration()} because it is the whole of the #91 decision
     * and it is pure: a collision reported by the binding, otherwise the type of the rejection the
     * holder handed back.
     *
     * <p>A rejection of {@code null} means the holder never rejected the document — it parsed —
     * and the binding is what failed, with something other than a collision. That case is fatal
     * too, and deliberately so. The fallback exists for a file that describes no gating, and the
     * file having parsed <em>is</em> the establishment that it describes some: it named tiers this
     * server then could not turn into a gate table. Landing on {@link PluginConfig#defaults()}
     * there declares no tiers at all, which is item gating off server-wide for a file that asked
     * for it — the same armed-but-permissive outcome #91 exists to remove, reached through the
     * least-understood path of the three. An unclassifiable failure is the last place to guess
     * permissive.
     *
     * @param collided  whether the gate compiler rejected the candidate over a tier collision
     * @param rejection the failure that rejected the document, or {@code null} if the document
     *                  parsed and the binding is what failed
     */
    static ReloadOutcome rejectionOutcome(boolean collided, ConfigLoadException rejection) {
        if (collided) {
            return ReloadOutcome.GATES_REJECTED;
        }
        if (rejection == null) {
            return ReloadOutcome.GATES_UNBUILDABLE;
        }
        if (rejection instanceof ConfigVersionException) {
            return ReloadOutcome.CONFIG_VERSION_UNSUPPORTED;
        }
        return rejection instanceof UnenforceableGateException
                ? ReloadOutcome.GATE_UNENFORCEABLE
                : ReloadOutcome.CONFIG_REJECTED;
    }

    /**
     * Re-reads {@code config.yml}, compiles the item gates from the <em>candidate</em> snapshot, and
     * publishes both only if each succeeded.
     *
     * <p>The compile deliberately happens before the snapshot is published. Compiling afterwards
     * would leave a rejected collision with the operator's new configuration live beside the old
     * material assignments — {@code tierFor} would hand a listener an {@code ItemTier} that is not
     * in the live snapshot at all, and the two would stay out of step until the next successful
     * reload. {@link ConfigSnapshotHolder#reload(ConfigSource, ConfigSnapshotHolder.SnapshotBinding)}
     * exists for exactly this ordering.
     *
     * <p>Nothing is ever mutated in place, so {@code /asr reload} flushes the old table simply by
     * making it unreachable.
     *
     * <p>Four things happen here, and the order is the point: parse the candidate, compile the gate
     * table <em>from the candidate</em>, publish both, then refresh what was derived from the
     * previous configuration. The progression cache is refreshed last and only on the applied path.
     * Invalidating it after a rejected reload would throw away good captures because a file failed
     * to parse — the mirror image of publishing a snapshot beside a stale table, and wrong for the
     * same reason. It is also why {@code primeOnlinePlayers} is handed {@link #configuration()},
     * the snapshot that is now live, rather than the candidate it was compiled from.
     *
     * <p>{@link #configLock} serialises writers through parse, compile, publication and cache
     * invalidation. Readers never take it: one volatile write publishes the immutable configuration
     * and its exact compiled table together, while an in-flight reader retains its previous pair.
     */
    private ReloadOutcome applyConfiguration() {
        synchronized (configLock) {
            if (!migrateConfigFile()) {
                return ReloadOutcome.CONFIG_VERSION_UNSUPPORTED;
            }
            List<String> gateWarnings = new ArrayList<>();
            AtomicBoolean collided = new AtomicBoolean();
            AtomicReference<ConfigLoadException> rejection = new AtomicReference<>();

            Optional<ItemGateSnapshot> compiled =
                    configHolder.reload(fileSource(), candidate -> {
                        try {
                            return new ItemGateSnapshot(candidate,
                                    MaterialGates.compile(candidate.itemProgression(), gateWarnings));
                        } catch (GateCollisionException collision) {
                            collided.set(true);
                            throw collision;
                        }
                    }, rejection::set);

            if (compiled.isEmpty()) {
                return rejectionOutcome(collided.get(), rejection.get());
            }

            this.itemGateSnapshot = compiled.get();
            configHolder.logWarnings(gateWarnings);
            getLogger().info("Item gates compiled: " + compiled.get().gates().size() + " materials across "
                    + compiled.get().config().itemProgression().gatedItems().size() + " tiers.");

            if (progression != null) {
                // Null during onEnable, which calls this before the manager exists and primes
                // online players itself afterwards.
                //
                // A new configuration can require advancements no live snapshot ever queried, so
                // every capture is stale. Dropping them is cache state, not configuration state, so
                // the swap alone does not fix it.
                progression.onConfigurationReloaded();
                // Re-prime rather than reset: an emptied "already told" set would make the next
                // advancement any online player earns re-announce every gate they cleared weeks
                // ago, once per reload, to everyone. Priming dispatches through each player's
                // EntityScheduler, so it must be given the configuration that is live by then.
                //
                // Dispatched to the global region rather than run here: since #72 the caller is the
                // AsyncScheduler, and walking the online player list is the global region's to do.
                // The snapshot is captured now, on the thread that published it, so the loop cannot
                // pick up a later one and prime against a configuration this reload did not apply.
                PluginConfig applied = configuration();
                getServer().getGlobalRegionScheduler().run(this, task -> primeOnlinePlayers(applied));
            }
            return ReloadOutcome.APPLIED;
        }
    }

    /**
     * Records what every online player already satisfies, without announcing any of it.
     *
     * <p>Priming reads {@code getStatistic} and {@code getAdvancementProgress}, which on Folia are
     * owned by the player's region — so each player's priming is dispatched to their own
     * {@code EntityScheduler} rather than run in a loop on the calling thread. Walking the online
     * player list to build that loop belongs to the global region, so call this from there or from
     * {@code onEnable}, never from the {@code AsyncScheduler}. The retired callback
     * is {@code null} because a player who is gone before the task runs needs nothing done; the
     * {@code isOnline} guard covers the same case for a player who leaves in between.
     *
     * <p>Arming follows priming in the same task, and must: what a player is still waiting on is
     * exactly what priming has just established, and {@link UnlockWatch#refresh} evaluates, so it
     * needs the region thread this task already runs on and the same snapshot priming used. Both
     * callers need it. At {@code onEnable} these players never fire {@code PlayerJoinEvent} for this
     * listener, so nothing else would ever arm them for the whole session; after an
     * {@code /asr reload} a gate that has just become time-driven has no advancement left to fire
     * on. {@code refresh} is idempotent and disarms as readily as it arms, so a reload that goes the
     * other way — a time-driven gate becoming advancement-driven — cancels the now-pointless task
     * here too.
     *
     * <p>The idle reminder (#4) is refreshed in the same task and for the same two reasons, with one
     * of its own: {@code idle-reminder.enabled} is a key a reload can flip in either direction, and
     * nothing else in the plugin would notice that it had.
     */
    private void primeOnlinePlayers(PluginConfig config) {
        ProgressionListener listener = progressionListener;
        IdleReminderEngine reminders = idleReminders;
        TemplateDuplicationListener templates = templateDuplicationListener;
        for (Player player : getServer().getOnlinePlayers()) {
            player.getScheduler().run(this, task -> {
                if (!player.isOnline()) {
                    return;
                }
                progression.primeUnlocks(player, config);
                if (templates != null) {
                    // Players already online on enable or reload have no join event to update the
                    // record used by Crafters, including advancements earned while trims were off.
                    templates.refresh(player, config);
                }
                if (reminders != null) {
                    // Both callers need this and for the same reason the watch below does. At
                    // onEnable these players never fire PlayerJoinEvent for PlayerIdleListener, so
                    // nothing else would arm them all session; after an /asr reload this is what
                    // turns idle-reminder.enabled on or off under players who are already here.
                    // refresh is idempotent and disarms as readily as it arms.
                    reminders.refresh(player, config);
                }
                if (listener != null) {
                    // Null only on the startup path, where applyConfiguration runs before the
                    // listener exists -- and that call is itself skipped, because progression is
                    // null then too. onEnable primes explicitly once both are built.
                    listener.watch().refresh(player, config);
                }
            }, null);
        }
    }

    /**
     * Reads {@code config.yml} through {@link BukkitConfigSection#load(File)} rather than
     * {@code reloadConfig()} or a bare {@code YamlConfiguration}, for two reasons that both matter
     * on a live server:
     *
     * <ul>
     *   <li>{@code reloadConfig()} swallows a syntax error and hands back an empty configuration,
     *       which would silently reset every key to its default. {@code load} surfaces the failure
     *       as a {@link ConfigLoadException} so the previous snapshot can be kept instead.</li>
     *   <li>Bukkit's loader splits a dotted key into a path on the way in, so an operator-chosen
     *       tier id such as {@code my.tier} would be restructured into a section {@code my} holding
     *       {@code tier}. {@code load} disables the path separator before parsing, so this reads a
     *       document exactly as the test suite does.</li>
     * </ul>
     */
    private ConfigSource fileSource() {
        final File file = new File(getDataFolder(), "config.yml");
        return () -> BukkitConfigSection.load(file);
    }

    /**
     * Upgrades an older {@code config.yml} to the current schema before it is parsed: missing keys
     * are added with their shipped (off) defaults, everything else is left as written, and the
     * original is saved under {@code backups/} first. See {@link ConfigMigrator}.
     *
     * <p>Runs on every load, so a stale file pasted in before {@code /asr reload} is upgraded the
     * same way as one found at startup. Caller holds {@link #configLock}; file I/O, so never a
     * region thread.
     *
     * @return {@code false} when the file declares a version this build cannot read, which the
     *         caller treats as a rejection; {@code true} otherwise, including when the migration
     *         itself failed on I/O, because the original is then intact and still loads as it did
     *         before this build
     */
    private boolean migrateConfigFile() {
        Path dataFolder = getDataFolder().toPath();
        try {
            Optional<ConfigMigrator.Result> migrated = ConfigMigrator.migrateFile(
                    dataFolder.resolve("config.yml"),
                    dataFolder.resolve(ProfileApplier.BACKUP_DIRECTORY),
                    Instant.now(), ZoneId.systemDefault());
            migrated.ifPresent(result -> {
                ConfigMigrator.Outcome outcome = result.outcome();
                getLogger().info("Migrated config.yml from "
                        + (outcome.from() == 0 ? "the unversioned shape" : "version " + outcome.from())
                        + " to version " + outcome.to() + ". The previous file is saved as "
                        + result.backup().getFileName() + " in backups/. Added "
                        + (outcome.added().isEmpty() ? "no keys" : String.join(", ", outcome.added()))
                        + ".");
                for (String key : outcome.changed()) {
                    // The one value a migration rewrites: shipped true by v0.1.x, enforced by
                    // nothing, so true now would switch on a rule this server never ran.
                    getLogger().warning("Migrating config.yml changed " + key + " from true to false. "
                            + "Versions before config-version 1 shipped it true but never enforced it, "
                            + "so false keeps this server doing what it did. Set it back to true and "
                            + "run /asr reload to turn the rule on.");
                }
                if (!outcome.skipped().isEmpty()) {
                    getLogger().warning("Could not place " + String.join(", ", outcome.skipped())
                            + " in config.yml; it uses the shipped default until you add it.");
                }
            });
            return true;
        } catch (ConfigVersionException unsupported) {
            getLogger().severe(unsupported.getMessage());
            return false;
        } catch (IOException failure) {
            getLogger().log(Level.SEVERE, "Could not migrate config.yml to the current schema; "
                    + "reading it as it is. Keys added by newer versions use their shipped defaults.",
                    failure);
            return true;
        }
    }

    /** A state file in the data folder, read and written through its {@code state-version}. */
    private VersionedStateFile stateFile(String name) {
        return new VersionedStateFile(name,
                new YamlStateFile(new File(getDataFolder(), name).toPath()));
    }

    /**
     * Stamps each unversioned state file with the current {@code state-version}. See
     * {@link VersionedStateFile}. Runs in {@code onEnable} before the stores load; file I/O.
     *
     * @return {@code false} when a file declares a version this build cannot read, which stops
     *         startup; {@code true} otherwise, including when a file could not be read at all,
     *         since its store then reports it and handles it as damage
     */
    private boolean migrateStateFiles(List<VersionedStateFile> files) {
        try {
            for (VersionedStateFile file : VersionedStateFile.migrateAll(files)) {
                getLogger().info("Marked " + file.name() + " as " + VersionedStateFile.VERSION_KEY
                        + " " + VersionedStateFile.STATE_VERSION + ". Its contents are unchanged.");
            }
            return true;
        } catch (StateVersionException unsupported) {
            getLogger().severe("AntiSpeedrun will not start: " + unsupported.getMessage());
            return false;
        }
    }
}
