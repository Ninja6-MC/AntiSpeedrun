package com.ninja6.antispeedrun.probe;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import com.ninja6.antispeedrun.AntiSpeedrunPlugin;
import com.ninja6.antispeedrun.progression.TrimProgressionManager;
import com.ninja6.antispeedrun.storage.CreditSource;
import com.ninja6.antispeedrun.storage.CustomBlockLedger;
import com.ninja6.antispeedrun.storage.CustomBlockRegistry;
import com.ninja6.antispeedrun.storage.ExploredStructureStore;
import com.ninja6.antispeedrun.storage.PersonalCredit;
import com.ninja6.antispeedrun.storage.PersonalCreditStore;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.advancement.Advancement;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.EnderDragonPart;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Wither;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockDispenseLootEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockDispenseArmorEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.TradeSelectEvent;
import org.bukkit.event.player.PlayerAttemptPickupItemEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.RemoteServerCommandEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.generator.structure.Structure;
import org.bukkit.generator.structure.StructurePiece;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;

/**
 * The integration harness's observer (scripts/integration/README.md). It changes nothing it was
 * not asked to: every observing handler runs at MONITOR and only logs one {@code ASRPROBE} line,
 * which the harness parses.
 *
 * <p>The damage line reports what AntiSpeedrun's own handler compares against, the damage type and
 * the final damage, so a probe can tell "the rule refused this hit" apart from "the hit never
 * landed". The pickup, click, trade, portal and world lines do the same for the gates.
 *
 * <p>The console-only {@code /asrprobe} command answers what vanilla commands cannot on every
 * platform: Folia has no {@code /data}, so an entity's health and a player's whereabouts are read
 * here, each on the thread that owns the entity. Its {@code teleport} is the one thing the plugin
 * does rather than observes: a plugin teleport, which the deliberate-teleport contract (#135) is
 * about. Two more act rather than observe, for the personal-credit probes: {@code loot} replaces
 * the contents of the next loot the server generates, so a vanilla chest, vault or suspicious
 * block yields a known item through the server's own path, {@code nodrops} disables the drops of a
 * player's next block break, as a protection plugin may, and {@code npc} sets the {@code NPC}
 * metadata an NPC plugin would. For the trim probes, {@code structure} reports what the structure
 * API returns for a chunk, {@code enter} moves a player into a piece of a generated structure and
 * {@code explored} reads or clears the trim structures recorded for a player.
 */
public final class ProbePlugin extends JavaPlugin implements Listener {

    private static final String BYPASS = "antispeedrun.bypass.anticheese";

    /** Every id AntiSpeedrun's explored-structure store can hold. */
    private static final List<String> EXPLORED_IDS = List.of(
            TrimProgressionManager.ANCIENT_CITY.id(), TrimProgressionManager.ANCIENT_CITY_LOOT_ID,
            TrimProgressionManager.BASTION.id(), TrimProgressionManager.END_CITY.id());

    /** The scoreboard tag a probe gives every entity it summons and later asks about. */
    private static final String TAG = "asrp";

    /** Far enough that Folia never treats a {@code hop} as a move inside the player's own region. */
    private static final double HOP_BLOCKS = 1024;

    /** Tagged entities in a loaded world, so a health query never searches a world. */
    private final Map<UUID, Entity> tracked = new ConcurrentHashMap<>();

    /** What the next generated or dispensed loot is replaced with, once; null when not armed. */
    private final AtomicReference<ItemStack> nextLoot = new AtomicReference<>();

    /** The player whose next block break has its drops disabled, once; null when not armed. */
    private final AtomicReference<String> noDrops = new AtomicReference<>();
    /** The player whose next vehicle exit is cancelled, once; null when not armed. */
    private final AtomicReference<String> holdInVehicle = new AtomicReference<>();
    private final AtomicReference<String> cancelFrame = new AtomicReference<>();
    /** The permission attachment {@code permission} gave each player, to take back on {@code off}. */
    private final Map<UUID, PermissionAttachment> permissions = new ConcurrentHashMap<>();
    /** A reader over AntiSpeedrun's custom block record, made on first use. */
    private final AtomicReference<CustomBlockRegistry> customBlocks = new AtomicReference<>();

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) {
            sender.sendMessage("asrprobe answers the integration harness's console only.");
            return true;
        }
        if (args.length == 1 && args[0].equals("gate-snapshot")) {
            GateSnapshotProbe.start(this);
        } else if (args.length == 3 && args[0].equals("health")) {
            health(args[1].toUpperCase(Locale.ROOT), args[2]);
        } else if (args.length == 3 && args[0].equals("where")) {
            where(args[1], args[2]);
        } else if (args.length == 3 && args[0].equals("inventory")) {
            inventory(args[1], args[2]);
        } else if ((args.length == 6 || args.length == 7 && List.of("expect", "hop").contains(args[6]))
                && args[0].equals("teleport")) {
            teleport(args);
        } else if (args.length == 7 && args[0].equals("remote-event")) {
            remoteEvent(args);
        } else if (args.length == 9 && (args[0].equals("near") || args[0].equals("remove"))) {
            near(args);
        } else if (args.length == 4 && args[0].equals("frame")) {
            frame(args[1], args[2], args[3]);
        } else if (args.length == 3 && args[0].equals("potion-effects")) {
            Player player = Bukkit.getPlayerExact(args[1]);
            if (player != null) player.getScheduler().run(this, task ->
                    log("potion-effects query=" + args[2]
                            + " speed=" + player.hasPotionEffect(org.bukkit.potion.PotionEffectType.SPEED)
                            + " poison=" + player.hasPotionEffect(org.bukkit.potion.PotionEffectType.POISON)), null);
        } else if (args.length == 3 && args[0].equals("brewed")) {
            Player player = Bukkit.getPlayerExact(args[1]);
            var target = (AntiSpeedrunPlugin) Bukkit.getPluginManager().getPlugin("AntiSpeedrun");
            log("brewed query=" + args[2] + " speed=" + (player != null
                    && target.brewedEffects().hasBrewed(player.getUniqueId(), "speed")));
        } else if (args.length == 3 && args[0].equals("credits")) {
            credits(args[1], args[2]);
        } else if (args.length == 6 && args[0].equals("container")) {
            container(args);
        } else if ((args.length == 3 || args.length == 2 && args[1].equals("off")) && args[0].equals("loot")) {
            loot(args);
        } else if (args.length == 2 && args[0].equals("nodrops")) {
            noDrops.set(args[1]);
            log("nodrops armed=" + args[1]);
        } else if (args.length == 2 && args[0].equals("hold")) {
            boolean off = args[1].equals("off");
            holdInVehicle.set(off ? null : args[1]);
            log(off ? "hold off" : "hold armed=" + args[1]);
        } else if (args.length == 3 && args[0].equals("npc") && (args[2].equals("on") || args[2].equals("off"))) {
            npc(args[1], args[2].equals("on"));
        } else if (args.length == 4 && args[0].equals("explored")
                && (args[2].equals("show") || args[2].equals("clear"))) {
            explored(args[1], args[2].equals("clear"), args[3]);
        } else if (args.length == 4 && args[0].equals("advancement")) {
            advancement(args[1], args[2], args[3]);
        } else if (args.length == 6 && args[0].equals("structure")) {
            structureAt(args);
        } else if (args.length == 7 && args[0].equals("enter")) {
            enter(args);
        } else if (args.length == 4 && args[0].equals("permission")
                && (args[3].equals("on") || args[3].equals("off"))) {
            permission(args[1], args[2], args[3].equals("on"));
        } else if (args.length == 6 && args[0].equals("custom-block")) {
            customBlock(args);
        } else {
            log("usage health <entity-type> <query> | where <player> <query> | inventory <player> <query> "
                    + "| teleport <player> <world> <x> <y> <z> [expect|hop] "
                    + "| remote-event <player> <world> <x> <y> <z> <allowed|cancelled|denied> "
                    + "| near|remove <dimension> <x> <y> <z> <radius> <entity-type> <item-or-any> <query> "
                    + "| credits <player> <query> | container <dimension> <x> <y> <z> <query> "
                    + "| loot <material> <count> | loot off | nodrops <player> | hold <player>|off | npc <player> on|off "
                    + "| advancement <player> <key> <query> | explored <player> show|clear <query> "
                    + "| structure <dimension> <structure> <x> <z> <query> "
                    + "| enter <player> <dimension> <structure> <x> <z> <query> "
                    + "| permission <player> <node> on|off | custom-block <dimension> <x> <y> <z> <query>");
        }
        return true;
    }

    /** Reads the server's inventory, including book metadata and bundle contents, on its owner. */
    private void inventory(String name, String query) {
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            log("inventory query=" + query + " offline");
            return;
        }
        player.getScheduler().run(this, task -> {
            int guides = 0;
            int bundledDiamonds = 0;
            BookMeta guide = null;
            NamespacedKey marker = new NamespacedKey("antispeedrun", "journey-book");
            for (ItemStack item : player.getInventory().getContents()) {
                if (item == null) continue;
                if (item.getItemMeta() instanceof BookMeta book
                        && book.getPersistentDataContainer().has(marker, PersistentDataType.BYTE)) {
                    guides += item.getAmount();
                    guide = book;
                }
                if (item.getItemMeta() instanceof BundleMeta bundle) {
                    for (ItemStack nested : bundle.getItems()) {
                        if (nested.getType() == Material.DIAMOND) bundledDiamonds += nested.getAmount();
                    }
                }
            }
            String text = guide == null ? "" : String.join("\n", guide.getPages());
            String encoded = Base64.getEncoder().encodeToString(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            log("inventory query=" + query + " guides=" + guides + " bundled-diamonds=" + bundledDiamonds
                    + " pages=" + (guide == null ? 0 : guide.getPageCount())
                    + " title=" + (guide == null ? "none" : guide.getTitle().replace(' ', '_'))
                    + " author=" + (guide == null ? "none" : guide.getAuthor().replace(' ', '_'))
                    + " text=" + (encoded.isEmpty() ? "none" : encoded));
        }, null);
    }

    private void frame(String name, String action, String query) {
        if (action.equals("cancel-next")) {
            cancelFrame.set(name);
            log("frame query=" + query + " armed=" + name);
            return;
        }
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            log("frame query=" + query + " offline");
            return;
        }
        player.getScheduler().run(this, task -> {
            log("frame-state query=" + query + " player=" + player.getLocation()
                    + " inventory=" + java.util.Arrays.stream(player.getInventory().getContents())
                            .filter(stack -> stack != null && stack.getType() == Material.ELYTRA)
                            .mapToInt(ItemStack::getAmount).sum());
            org.bukkit.entity.ItemFrame closest = null;
            double distance = Double.MAX_VALUE;
            for (Entity entity : player.getNearbyEntities(12, 12, 12)) {
                if (entity instanceof Item item && item.getItemStack().getType() == Material.ELYTRA) {
                    log("frame-drop query=" + query + " at=" + item.getLocation()
                            + " delay=" + item.getPickupDelay());
                }
                if (entity instanceof org.bukkit.entity.ItemFrame found) {
                    double d = found.getLocation().distanceSquared(player.getLocation());
                    if (d < distance) { closest = found; distance = d; }
                }
            }
            if (closest == null) {
                log("frame query=" + query + " none");
                return;
            }
            org.bukkit.entity.ItemFrame chosen = closest;
            chosen.getScheduler().run(this, frameTask -> {
                if (action.equals("stage") || action.equals("approach")) {
                    org.bukkit.block.BlockFace facing = chosen.getFacing();
                    Location at = chosen.getLocation();
                    double offset = action.equals("stage") ? 2.5 : 0.75;
                    Location to = at.clone().add(facing.getModX() * offset, 0, facing.getModZ() * offset);
                    to.setY(at.getBlockY() - 1);
                    player.teleportAsync(to, PlayerTeleportEvent.TeleportCause.PLUGIN).thenAccept(moved ->
                            log("frame query=" + query + " moved=" + moved + " facing=" + facing
                                    + " to=" + to.getX() + "," + to.getY() + "," + to.getZ()));
                } else {
                    log("frame query=" + query + " item=" + chosen.getItem().getType()
                            + " natural=" + naturalFrame(chosen));
                }
            }, null);
        }, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDispense(BlockDispenseEvent event) {
        log("dispense kind=" + (event instanceof BlockDispenseArmorEvent ? "armor" : "drop")
                + " item=" + event.getItem().getType() + " cancelled=" + event.isCancelled()
                + " target=" + (event instanceof BlockDispenseArmorEvent armor
                        ? armor.getTargetEntity().getType() : "none")
                + " block=" + event.getBlock().getX() + "," + event.getBlock().getY()
                + "," + event.getBlock().getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void frameBreak(org.bukkit.event.hanging.HangingBreakEvent event) {
        if (event.getEntity() instanceof org.bukkit.entity.ItemFrame frame) {
            Entity remover = event instanceof org.bukkit.event.hanging.HangingBreakByEntityEvent byEntity
                    ? byEntity.getRemover() : null;
            log("frame-break at=" + frame.getLocation() + " cause=" + event.getCause()
                    + " remover=" + (remover == null ? "none" : remover.getType())
                    + " cancelled=" + event.isCancelled());
        }
    }

    private static boolean naturalFrame(org.bukkit.entity.ItemFrame frame) {
        return frame.getPersistentDataContainer().has(new NamespacedKey("antispeedrun", "natural-elytra-frame"),
                org.bukkit.persistence.PersistentDataType.BYTE);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void frameSpawn(EntityAddToWorldEvent event) {
        if (event.getEntity() instanceof Item item && item.getItemStack().getType() == Material.ELYTRA) {
            log("elytra-drop at=" + item.getLocation() + " delay=" + item.getPickupDelay());
        }
        if (event.getEntity() instanceof org.bukkit.entity.ItemFrame frame
                && frame.getItem().getType() == Material.ELYTRA) {
            Location at = frame.getLocation();
            log("elytra-spawn x=" + at.getBlockX() + " y=" + at.getBlockY() + " z=" + at.getBlockZ()
                    + " natural=" + naturalFrame(frame));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void cancelFrame(io.papermc.paper.event.player.PlayerItemFrameChangeEvent event) {
        String armed = cancelFrame.get();
        if (event.getPlayer().getName().equals(armed) && cancelFrame.compareAndSet(armed, null)) {
            event.setCancelled(true);
            log("frame-cancel player=" + armed);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void frameChanged(io.papermc.paper.event.player.PlayerItemFrameChangeEvent event) {
        log("frame-change player=" + event.getPlayer().getName() + " action=" + event.getAction()
                + " item=" + event.getItemStack().getType() + " cancelled=" + event.isCancelled());
    }

    /**
     * Counts the entities of a type within a radius of a point, on the thread that owns the point.
     * Folia refuses a positional selector from the console, which runs on no region; for an item,
     * only stacks of the named material count. {@code remove} also removes what it counts.
     */
    private void near(String[] args) {
        String query = args[8];
        NamespacedKey key = NamespacedKey.fromString(args[1]);
        World world = key == null ? null : Bukkit.getWorld(key);
        if (world == null) {
            log("near query=" + query + " unknown-world");
            return;
        }
        Location at = new Location(world, Double.parseDouble(args[2]), Double.parseDouble(args[3]),
                Double.parseDouble(args[4]));
        double radius = Double.parseDouble(args[5]);
        String type = args[6].toUpperCase(Locale.ROOT);
        String material = args[7].toUpperCase(Locale.ROOT);
        boolean remove = args[0].equals("remove");
        Bukkit.getRegionScheduler().execute(this, at, () -> {
            int count = 0;
            for (Entity entity : world.getNearbyEntities(at, radius, radius, radius)) {
                if (!entity.getType().name().equals(type)
                        || entity.getLocation().distance(at) > radius) {
                    continue;
                }
                if (!material.equals("ANY") && !(entity instanceof Item item
                        && item.getItemStack().getType().name().equals(material))) {
                    continue;
                }
                count++;
                if (remove) {
                    entity.remove();
                }
            }
            log("near query=" + query + " count=" + count);
        });
    }

    /**
     * Logs every personal credit a player holds, as AntiSpeedrun's store has it: for each credit its
     * sources ({@code none} when not held) and whether it counts under the live
     * {@code count-structure-loot}, which is what the gates read.
     */
    private void credits(String name, String query) {
        if (!(Bukkit.getPluginManager().getPlugin("AntiSpeedrun") instanceof AntiSpeedrunPlugin target)) {
            log("credits query=" + query + " no-antispeedrun");
            return;
        }
        Player online = Bukkit.getPlayerExact(name);
        OfflinePlayer player = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        if (player == null) {
            log("credits query=" + query + " unknown-player");
            return;
        }
        PersonalCreditStore store = target.personalCredits();
        boolean countLoot = target.configuration().itemProgression().countStructureLoot();
        StringBuilder line = new StringBuilder("credits query=" + query + " count-loot=" + countLoot);
        for (PersonalCredit credit : PersonalCredit.values()) {
            List<String> sources = new ArrayList<>();
            for (CreditSource source : store.sources(player.getUniqueId(), credit)) {
                sources.add(source.id());
            }
            sources.sort(null);
            line.append(' ').append(credit.id()).append('=')
                    .append(sources.isEmpty() ? "none" : String.join(",", sources))
                    .append('/').append(store.has(player.getUniqueId(), credit, countLoot));
        }
        log(line.toString());
    }

    /** Logs the slots of the container block at a point, read on the region that owns it. */
    private void container(String[] args) {
        String query = args[5];
        NamespacedKey key = NamespacedKey.fromString(args[1]);
        World world = key == null ? null : Bukkit.getWorld(key);
        if (world == null) {
            log("container query=" + query + " unknown-world");
            return;
        }
        Location at = new Location(world, Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                Integer.parseInt(args[4]));
        Bukkit.getRegionScheduler().execute(this, at, () -> {
            if (!(at.getBlock().getState(false) instanceof Container container)) {
                log("container query=" + query + " block=" + at.getBlock().getType().name() + " slots=none");
                return;
            }
            Inventory inventory = container.getInventory();
            List<String> slots = new ArrayList<>();
            for (int slot = 0; slot < inventory.getSize(); slot++) {
                ItemStack item = inventory.getItem(slot);
                if (item != null && !item.getType().isAir()) {
                    slots.add(slot + ":" + item.getType().name() + ":" + item.getAmount());
                }
            }
            log("container query=" + query + " block=" + at.getBlock().getType().name()
                    + " slots=" + (slots.isEmpty() ? "empty" : String.join(",", slots)));
        });
    }

    /** Arms, or with {@code off} disarms, the one-shot replacement of the next loot generated. */
    private void loot(String[] args) {
        if (args.length == 2) {
            nextLoot.set(null);
            log("loot armed=none");
            return;
        }
        Material material = Material.matchMaterial(args[1]);
        if (material == null) {
            log("loot armed=unknown-material");
            return;
        }
        nextLoot.set(new ItemStack(material, Integer.parseInt(args[2])));
        log("loot armed=" + material.name() + ":" + args[2]);
    }

    /**
     * Logs the trim structures AntiSpeedrun's store has recorded for a player, after clearing
     * every one of them first with {@code clear}, so a probe starts from a known record.
     */
    private void explored(String name, boolean clear, String query) {
        if (!(Bukkit.getPluginManager().getPlugin("AntiSpeedrun") instanceof AntiSpeedrunPlugin target)) {
            log("explored query=" + query + " no-antispeedrun");
            return;
        }
        Player online = Bukkit.getPlayerExact(name);
        OfflinePlayer player = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        if (player == null) {
            log("explored query=" + query + " unknown-player");
            return;
        }
        ExploredStructureStore store = target.exploredStructures();
        UUID id = player.getUniqueId();
        List<String> ids = new ArrayList<>();
        for (String structure : EXPLORED_IDS) {
            if (clear) {
                store.record(id, structure, false);
            }
            if (store.hasExplored(id, structure)) {
                ids.add(structure);
            }
        }
        log("explored query=" + query + " ids=" + (ids.isEmpty() ? "none" : String.join(",", ids)));
    }

    /** Logs whether a player has completed an advancement, read on the thread that owns them. */
    private void advancement(String name, String key, String query) {
        Player player = Bukkit.getPlayerExact(name);
        NamespacedKey id = NamespacedKey.fromString(key);
        Advancement advancement = id == null ? null : Bukkit.getAdvancement(id);
        if (player == null || advancement == null) {
            log("advancement query=" + query + " unknown");
            return;
        }
        Runnable gone = () -> log("advancement query=" + query + " unknown");
        if (player.getScheduler().run(this, task -> log("advancement query=" + query + " key=" + id
                + " done=" + player.getAdvancementProgress(advancement).isDone()), gone) == null) {
            gone.run();
        }
    }

    /**
     * Logs what the structure API reports for one structure in the chunk at {@code x z}, read on
     * the region that owns it.
     */
    private void structureAt(String[] args) {
        String query = args[5];
        NamespacedKey key = NamespacedKey.fromString(args[1]);
        World world = key == null ? null : Bukkit.getWorld(key);
        Structure structure = structure(args[2]);
        if (world == null || structure == null) {
            log("structure query=" + query + " unknown");
            return;
        }
        int x = Integer.parseInt(args[3]);
        int z = Integer.parseInt(args[4]);
        Bukkit.getRegionScheduler().execute(this, new Location(world, x, 0, z), () -> log(
                "structure query=" + query + " " + describe(world.getStructures(x >> 4, z >> 4, structure))));
    }

    /**
     * Moves a player into a generated structure: to the centre of the largest piece of the
     * structure the structure API finds in the chunk at {@code x z}. Logs what the API reported,
     * the piece chosen and where the player was sent, so a run records how the API behaved there.
     */
    private void enter(String[] args) {
        String query = args[6];
        Player player = Bukkit.getPlayerExact(args[1]);
        NamespacedKey key = NamespacedKey.fromString(args[2]);
        World world = key == null ? null : Bukkit.getWorld(key);
        Structure structure = structure(args[3]);
        if (player == null || world == null || structure == null) {
            log("enter query=" + query + " unknown");
            return;
        }
        int x = Integer.parseInt(args[4]);
        int z = Integer.parseInt(args[5]);
        Bukkit.getRegionScheduler().execute(this, new Location(world, x, 0, z), () -> {
            Collection<GeneratedStructure> found = world.getStructures(x >> 4, z >> 4, structure);
            BoundingBox chosen = null;
            for (GeneratedStructure generated : found) {
                for (StructurePiece piece : generated.getPieces()) {
                    BoundingBox box = piece.getBoundingBox();
                    if (chosen == null || box.getVolume() > chosen.getVolume()) {
                        chosen = box;
                    }
                }
            }
            String described = describe(found);
            if (chosen == null) {
                log("enter query=" + query + " " + described + " piece=none");
                return;
            }
            Location to = new Location(world, Math.floor(chosen.getCenterX()) + 0.5,
                    Math.floor(chosen.getCenterY()), Math.floor(chosen.getCenterZ()) + 0.5);
            String piece = box(chosen);
            player.teleportAsync(to, PlayerTeleportEvent.TeleportCause.PLUGIN).thenAccept(
                    moved -> log("enter query=" + query + " " + described + " piece=" + piece
                            + " to=" + to.getBlockX() + "," + to.getBlockY() + "," + to.getBlockZ()
                            + " result=" + moved));
        });
    }

    private static Structure structure(String key) {
        NamespacedKey id = NamespacedKey.fromString(key);
        return id == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.STRUCTURE).get(id);
    }

    /**
     * How many structures were found, how many pieces they have, the first one's bounds and the
     * lowest block any piece covers.
     */
    private static String describe(Collection<GeneratedStructure> found) {
        int pieces = 0;
        Integer lowest = null;
        String bounds = "none";
        for (GeneratedStructure generated : found) {
            for (StructurePiece piece : generated.getPieces()) {
                pieces++;
                int minY = (int) piece.getBoundingBox().getMinY();
                lowest = lowest == null ? minY : Math.min(lowest, minY);
            }
            if (bounds.equals("none")) {
                bounds = box(generated.getBoundingBox());
            }
        }
        return "structures=" + found.size() + " pieces=" + pieces + " bounds=" + bounds
                + " lowest=" + (lowest == null ? "none" : lowest);
    }

    private static String box(BoundingBox box) {
        return (int) box.getMinX() + "," + (int) box.getMinY() + "," + (int) box.getMinZ() + ".."
                + (int) box.getMaxX() + "," + (int) box.getMaxY() + "," + (int) box.getMaxZ();
    }

    /**
     * Grants, or with {@code off} takes back, one permission node through an attachment this plugin
     * holds, as a permissions plugin would. The attachment lasts until it is taken back or the
     * player leaves.
     */
    private void permission(String name, String node, boolean on) {
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            log("permission player=" + name + " offline");
            return;
        }
        Runnable gone = () -> log("permission player=" + name + " offline");
        if (player.getScheduler().run(this, task -> {
            PermissionAttachment held = permissions.remove(player.getUniqueId());
            if (held != null) {
                held.remove();
            }
            if (on) {
                permissions.put(player.getUniqueId(), player.addAttachment(this, node, true));
            }
            log("permission player=" + name + " node=" + node + " value=" + player.hasPermission(node));
        }, gone) == null) {
            gone.run();
        }
    }

    /**
     * Logs the block at a point and what AntiSpeedrun's custom block record holds for it, read on
     * the region that owns it: the recorded material and rule ids, or {@code none}.
     */
    private void customBlock(String[] args) {
        String query = args[5];
        NamespacedKey key = NamespacedKey.fromString(args[1]);
        World world = key == null ? null : Bukkit.getWorld(key);
        if (world == null || !(Bukkit.getPluginManager().getPlugin("AntiSpeedrun") instanceof AntiSpeedrunPlugin target)) {
            log("custom-block query=" + query + " unknown");
            return;
        }
        CustomBlockRegistry registry = customBlocks.updateAndGet(
                held -> held != null ? held : new CustomBlockRegistry(target));
        Location at = new Location(world, Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                Integer.parseInt(args[4]));
        Bukkit.getRegionScheduler().execute(this, at, () -> {
            Block block = at.getBlock();
            CustomBlockLedger.Entry entry = registry.get(block);
            log("custom-block query=" + query + " block=" + block.getType().name() + " entry="
                    + (entry == null ? "none" : entry.material() + ":" + String.join(",", entry.rules())));
        });
    }

    /** Sets or clears the {@code NPC} metadata an NPC plugin such as Citizens puts on its players. */
    private void npc(String name, boolean on) {
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            log("npc player=" + name + " offline");
            return;
        }
        Runnable gone = () -> log("npc player=" + name + " offline");
        if (player.getScheduler().run(this, task -> {
            if (on) {
                player.setMetadata("NPC", new FixedMetadataValue(this, true));
            } else {
                player.removeMetadata("NPC", this);
            }
            log("npc player=" + name + " npc=" + player.hasMetadata("NPC"));
        }, gone) == null) {
            gone.run();
        }
    }

    /**
     * Logs the health of each live tagged entity of {@code type}, or that there is none. An entity
     * in its death animation is still in the world (a dragon for 200 ticks) but is skipped, as the
     * {@code @e} selector this replaces skipped it, so it can never answer for a newer one.
     */
    private void health(String type, String query) {
        int found = 0;
        for (Entity entity : tracked.values()) {
            if (!entity.getType().name().equals(type) || entity.isDead()) {
                continue;
            }
            found++;
            UUID id = entity.getUniqueId();
            Runnable gone = () -> log("health query=" + query + " uuid=" + id + " alive=false health=none");
            if (entity.getScheduler().run(this, task -> {
                boolean alive = entity.isValid() && !entity.isDead();
                String health = entity instanceof LivingEntity living ? format(living.getHealth()) : "none";
                log("health query=" + query + " uuid=" + id + " alive=" + alive + " health=" + health);
            }, gone) == null) {
                gone.run();
            }
        }
        if (found == 0) {
            log("health query=" + query + " none");
        }
    }

    /** Logs where a player is and what they hold, as the server has it. */
    private void where(String name, String query) {
        Player player = Bukkit.getPlayerExact(name);
        if (player == null) {
            log("where query=" + query + " offline");
            return;
        }
        Runnable gone = () -> log("where query=" + query + " offline");
        if (player.getScheduler().run(this, task -> {
            Location at = player.getLocation();
            log("where query=" + query + " world=" + at.getWorld().getName()
                    + " environment=" + at.getWorld().getEnvironment().name()
                    + " x=" + format(at.getX()) + " y=" + format(at.getY()) + " z=" + format(at.getZ())
                    + " vehicle=" + name(player.getVehicle())
                    + " dead=" + player.isDead()
                    + " op=" + player.isOp()
                    + " bypass=" + player.hasPermission("antispeedrun.bypass")
                    + " bypass-gates=" + player.hasPermission("antispeedrun.bypass.gates")
                    + " bypass-items=" + player.hasPermission("antispeedrun.bypass.items")
                    + " chest=" + (player.getInventory().getChestplate() == null ? "AIR"
                            : player.getInventory().getChestplate().getType()));
        }, gone) == null) {
            gone.run();
        }
    }

    /**
     * A plugin teleport, the kind another plugin's {@code /spawn} or {@code /home} performs. With
     * {@code expect}, it is first announced through {@link AntiSpeedrunPlugin#expectTeleport}, as a
     * plugin that moves players between dimensions on Folia is meant to (#135, #137). With
     * {@code hop}, a completed teleport is followed at once by another far across the same world,
     * which Folia performs by removing and re-adding the player (#315).
     */
    private void teleport(String[] args) {
        Player player = Bukkit.getPlayerExact(args[1]);
        World world = Bukkit.getWorld(args[2]);
        if (player == null || world == null) {
            log("teleport player=" + args[1] + " world=" + args[2] + " result=unknown-target");
            return;
        }
        Location to = new Location(world, Double.parseDouble(args[3]), Double.parseDouble(args[4]),
                Double.parseDouble(args[5]));
        boolean hop = args.length == 7 && args[6].equals("hop");
        if (args.length == 7 && !hop) {
            if (!(Bukkit.getPluginManager().getPlugin("AntiSpeedrun") instanceof AntiSpeedrunPlugin target)) {
                log("teleport player=" + player.getName() + " world=" + world.getName() + " result=no-antispeedrun");
                return;
            }
            target.expectTeleport(player, world);
        }
        player.teleportAsync(to, PlayerTeleportEvent.TeleportCause.PLUGIN).thenAccept(moved -> {
            log("teleport player=" + player.getName() + " world=" + world.getName() + " result=" + moved);
            if (hop && moved) {
                player.teleportAsync(to.clone().add(HOP_BLOCKS, 0, 0), PlayerTeleportEvent.TeleportCause.PLUGIN)
                        .thenAccept(again -> log("hop player=" + player.getName() + " world=" + world.getName()
                                + " result=" + again));
            }
        });
    }

    /** Dispatches through Bukkit's real remote-event handler list, then attempts plugin travel. */
    private void remoteEvent(String[] args) {
        Player player = Bukkit.getPlayerExact(args[1]);
        World world = Bukkit.getWorld(args[2]);
        if (player == null || world == null) {
            throw new IllegalArgumentException("unknown remote-event target");
        }
        String mode = args[6];
        if (!List.of("allowed", "cancelled", "denied").contains(mode)) {
            throw new IllegalArgumentException("unknown remote-event mode");
        }
        String line = "execute in " + world.getKey() + " run minecraft:tp " + player.getName()
                + " " + args[3] + " " + args[4] + " " + args[5];
        CommandSender sender = mode.equals("denied") ? player : Bukkit.getConsoleSender();
        RemoteServerCommandEvent event = new RemoteServerCommandEvent(sender, line);
        event.setCancelled(mode.equals("cancelled"));
        Bukkit.getPluginManager().callEvent(event);
        log("remote-event mode=" + mode + " cancelled=" + event.isCancelled());
        teleport(new String[]{"teleport", args[1], args[2], args[3], args[4], args[5]});
    }

    /** Keeps an armed player in their vehicle once, so a teleport that needs them out of it fails (#315). */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicleExit(VehicleExitEvent event) {
        String armed = holdInVehicle.get();
        if (event.getExited() instanceof Player player && player.getName().equals(armed)
                && holdInVehicle.compareAndSet(armed, null)) {
            event.setCancelled(true);
            log("hold player=" + armed + " vehicle=" + name(event.getVehicle()));
        }
    }

    /** Observes actual beacon pulses after the reward gate settles. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onBeaconEffect(EntityPotionEffectEvent event) {
        if (event.getCause() == EntityPotionEffectEvent.Cause.BEACON
                && event.getNewEffect() != null && event.getEntity() instanceof Player player) {
            log("beacon player=" + player.getName() + " cancelled=" + event.isCancelled());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdded(EntityAddToWorldEvent event) {
        Entity entity = event.getEntity();
        if (entity.getScoreboardTags().contains(TAG)) {
            tracked.put(entity.getUniqueId(), entity);
        }
        if (entity instanceof org.bukkit.entity.Evoker evoker
                && entity.getScoreboardTags().contains("raid-fixture")) {
            org.bukkit.Raid raid = evoker.getWorld().locateNearestRaid(evoker.getLocation(), 128);
            if (raid != null) {
                evoker.setRaid(raid);
                evoker.setWave(1);
            }
            log("evoker-raid joined=" + (evoker.getRaid() != null));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRemoved(EntityRemoveFromWorldEvent event) {
        tracked.remove(event.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLoad(ServerLoadEvent event) {
        Plugin target = Bukkit.getPluginManager().getPlugin("AntiSpeedrun");
        log("server name=" + Bukkit.getName() + " version=" + quote(Bukkit.getVersion())
                + " bukkit=" + Bukkit.getBukkitVersion()
                + " antispeedrun=" + (target == null ? "missing" : target.getDescription().getVersion())
                + " enabled=" + (target != null && target.isEnabled()));
    }

    /** Replaces generated loot when {@code loot} armed it. LOWEST, so every other plugin sees it. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void armLoot(LootGenerateEvent event) {
        ItemStack loot = nextLoot.getAndSet(null);
        if (loot != null) {
            event.setLoot(List.of(loot.clone()));
        }
    }

    /**
     * Disables the drops of the armed player's next break. HIGH, so AntiSpeedrun's HIGHEST and
     * MONITOR handlers see the break as one that drops nothing.
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void armNoDrops(BlockBreakEvent event) {
        String name = event.getPlayer().getName();
        String armed = noDrops.get();
        // compareAndSet compares references, so it is given the armed string itself.
        if (name.equals(armed) && noDrops.compareAndSet(armed, null)) {
            event.setDropItems(false);
            log("nodrops player=" + name + " block=" + event.getBlock().getType().name());
        }
    }

    /** The existing loot/nodrops controls also cover tagged Shulker and Evoker deaths. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void armShulkerDrops(org.bukkit.event.entity.EntityDeathEvent event) {
        if ((event.getEntityType() != org.bukkit.entity.EntityType.SHULKER
                && event.getEntityType() != org.bukkit.entity.EntityType.EVOKER)
                || !event.getEntity().getScoreboardTags().contains(TAG)) {
            return;
        }
        ItemStack loot = nextLoot.getAndSet(null);
        if (loot != null) {
            event.getDrops().clear();
            event.getDrops().add(loot.clone());
        }
        Player killer = event.getEntity().getKiller();
        String armed = noDrops.get();
        if (killer != null && killer.getName().equals(armed) && noDrops.compareAndSet(armed, null)) {
            event.getDrops().clear();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void shulkerDeath(org.bukkit.event.entity.EntityDeathEvent event) {
        if (event.getEntityType() == org.bukkit.entity.EntityType.SHULKER) {
            Player killer = event.getEntity().getKiller();
            var target = (AntiSpeedrunPlugin) Bukkit.getPluginManager().getPlugin("AntiSpeedrun");
            log("shulker-death killer=" + (killer == null ? "none" : killer.getName())
                    + " drops=" + items(event.getDrops()) + " credited=" + (killer != null
                    && target.personalCredits().has(killer.getUniqueId(), PersonalCredit.KILL_SHULKER, false)));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void evokerDeath(org.bukkit.event.entity.EntityDeathEvent event) {
        if (event.getEntity() instanceof org.bukkit.entity.Evoker evoker) {
            Player killer = evoker.getKiller();
            var target = (AntiSpeedrunPlugin) Bukkit.getPluginManager().getPlugin("AntiSpeedrun");
            log("evoker-death killer=" + (killer == null ? "none" : killer.getName())
                    + " raid=" + (evoker.getRaid() != null) + " drops=" + items(event.getDrops())
                    + " credited=" + (killer != null && target.personalCredits()
                            .has(killer.getUniqueId(), PersonalCredit.KILL_EVOKER, false)));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void raidOmen(org.bukkit.event.entity.EntityPotionEffectEvent event) {
        if (event.getEntity() instanceof Player player && event.getNewEffect() != null) {
            String type = event.getNewEffect().getType().getName();
            if (type.equals("BAD_OMEN") || type.equals("RAID_OMEN")) {
                log("raid-omen player=" + player.getName() + " type=" + type
                        + " duration=" + event.getNewEffect().getDuration());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void raidTriggered(org.bukkit.event.raid.RaidTriggerEvent event) {
        log("raid-trigger player=" + event.getPlayer().getName() + " id=" + event.getRaid().getId());
    }

    /** The same for a vault's dispensed loot. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void armDispensed(BlockDispenseLootEvent event) {
        ItemStack loot = nextLoot.getAndSet(null);
        if (loot != null) {
            event.setDispensedLoot(List.of(loot.clone()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLoot(LootGenerateEvent event) {
        log("loot-generate entity=" + (event.getEntity() == null ? "none" : event.getEntity().getName())
                + " table=" + event.getLootTable().getKey() + " plugin=" + event.isPlugin()
                + " holder=" + (event.getInventoryHolder() == null ? "none"
                        : event.getInventoryHolder().getClass().getSimpleName())
                + " items=" + items(event.getLoot()) + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDispensed(BlockDispenseLootEvent event) {
        log("loot-dispense player=" + (event.getPlayer() == null ? "none" : event.getPlayer().getName())
                + " block=" + event.getBlock().getType().name()
                + " items=" + items(event.getDispensedLoot()) + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        log("join name=" + player.getName() + " op=" + player.isOp()
                + " bypass=" + player.hasPermission("antispeedrun.bypass")
                + " anticheese-bypass=" + player.hasPermission(BYPASS));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDamage(EntityDamageEvent event) {
        Entity entity = event.getEntity();
        Entity victim = entity instanceof EnderDragonPart part ? part.getParent() : entity;
        if (!(victim instanceof EnderDragon) && !(victim instanceof Wither)) {
            return;
        }
        // A part's entity id is its dragon's plus one (head) to eight, in vanilla's part order.
        String part = entity instanceof EnderDragonPart ? "+" + (entity.getEntityId() - victim.getEntityId()) : "none";
        DamageSource source = event.getDamageSource();
        DamageType type = source.getDamageType();
        LivingEntity living = (LivingEntity) victim;
        log("damage victim=" + victim.getType().name() + " uuid=" + victim.getUniqueId() + " part=" + part
                + " type=" + key(type)
                + " bad-respawn-point=" + (type == DamageType.BAD_RESPAWN_POINT)
                + " causing=" + name(source.getCausingEntity())
                + " direct=" + name(source.getDirectEntity())
                + " cause=" + event.getCause().name()
                + " base=" + format(event.getDamage())
                + " final=" + format(event.getFinalDamage())
                + " cancelled=" + event.isCancelled()
                + " health=" + format(living.getHealth()));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCrystal(PlayerInteractEvent event) {
        Block block = event.getClickedBlock();
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || block == null || event.getItem() == null
                || event.getItem().getType() != Material.END_CRYSTAL) {
            return;
        }
        log("crystal-click player=" + event.getPlayer().getName()
                + " world=" + block.getWorld().getName()
                + " block=" + block.getX() + "," + block.getY() + "," + block.getZ()
                + " clicked=" + block.getType().name()
                + " use-item=" + event.useItemInHand().name()
                + " cancelled=" + (event.useItemInHand() == Event.Result.DENY));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPickup(PlayerAttemptPickupItemEvent event) {
        ItemStack stack = event.getItem().getItemStack();
        log("pickup player=" + event.getPlayer().getName() + " item=" + stack.getType().name()
                + " count=" + stack.getAmount() + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        log("block-break player=" + event.getPlayer().getName() + " block=" + block.getType().name()
                + " at=" + block.getX() + "," + block.getY() + "," + block.getZ()
                + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        log("block-place player=" + event.getPlayer().getName() + " block=" + block.getType().name()
                + " at=" + block.getX() + "," + block.getY() + "," + block.getZ()
                + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClick(InventoryClickEvent event) {
        InventoryType top = event.getView().getTopInventory().getType();
        if (top == InventoryType.CRAFTING
                && event.getAction() != org.bukkit.event.inventory.InventoryAction.PICKUP_FROM_BUNDLE
                && event.getAction() != org.bukkit.event.inventory.InventoryAction.PLACE_FROM_BUNDLE) {
            return;
        }
        ItemStack current = event.getCurrentItem();
        log("click player=" + event.getWhoClicked().getName() + " top=" + top.name()
                + " slot=" + event.getRawSlot() + " action=" + event.getAction().name()
                + " item=" + (current == null ? "none" : current.getType().name())
                + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTradeSelect(TradeSelectEvent event) {
        int index = event.getIndex();
        List<MerchantRecipe> recipes = event.getMerchant().getRecipes();
        String result = index >= 0 && index < recipes.size()
                ? recipes.get(index).getResult().getType().name() : "none";
        log("trade-select player=" + event.getWhoClicked().getName() + " index=" + index
                + " result=" + result + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPortal(PlayerPortalEvent event) {
        log("portal player=" + event.getPlayer().getName() + " cause=" + event.getCause().name()
                + " to=" + worldOf(event.getTo()) + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityPortal(EntityPortalEvent event) {
        log("entity-portal type=" + event.getEntity().getType().name()
                + " to=" + worldOf(event.getTo()) + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        log("world player=" + event.getPlayer().getName() + " from=" + event.getFrom().getName()
                + " to=" + event.getPlayer().getWorld().getName());
    }

    private void log(String line) {
        getLogger().info("ASRPROBE " + line);
    }

    private static String items(List<ItemStack> items) {
        List<String> names = new ArrayList<>();
        for (ItemStack item : items) {
            if (item != null && !item.getType().isAir()) {
                names.add(item.getType().name() + ":" + item.getAmount());
            }
        }
        return names.isEmpty() ? "none" : String.join(",", names);
    }

    private static String worldOf(Location location) {
        return location == null || location.getWorld() == null ? "none" : location.getWorld().getName();
    }

    private static String key(DamageType type) {
        try {
            return type.getKey().toString();
        } catch (RuntimeException | LinkageError e) {
            return String.valueOf(type).toLowerCase(Locale.ROOT);
        }
    }

    private static String name(Entity entity) {
        return entity == null ? "none" : entity.getType().name();
    }

    private static String format(double value) {
        return String.format(Locale.ROOT, "%.4f", value);
    }

    private static String quote(String value) {
        return "\"" + value.replace("\"", "'") + "\"";
    }
}
