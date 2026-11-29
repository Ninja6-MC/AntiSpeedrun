package com.ninja6.antispeedrun.listeners;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.entity.Allay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDispenseArmorEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.InventoryType.SlotType;
import org.bukkit.event.inventory.TradeSelectEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerAttemptPickupItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerPickupArrowEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Merchant;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.PlayerInventory;

import com.ninja6.antispeedrun.AntiSpeedrunPlugin;
import com.ninja6.antispeedrun.config.CustomGates;
import com.ninja6.antispeedrun.config.CustomGates.Restriction;
import com.ninja6.antispeedrun.gating.CustomItemReader;
import com.ninja6.antispeedrun.progression.PlayerStateMap;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.BundleContents;
import io.papermc.paper.datacomponent.item.Equippable;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent.ItemFrameChangeAction;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;

/**
 * The {@code custom-gates} restrictions on items: {@code pickup}, {@code withdraw} and {@code use}.
 * {@code place} and {@code break} belong to the placed-block side and are not read here.
 *
 * <h2>Routes</h2>
 *
 * The same routes {@link ItemProgressionListener} gates by material, tested here against the rules
 * an item's identity matches:
 *
 * <ul>
 *   <li><strong>pickup</strong>: walking over the item, whoever dropped or threw it, and collecting
 *       it as a stuck arrow or trident. There is no
 *       drop-recall exemption: the rule is a permission, and a player without it may not have the
 *       item back.</li>
 *   <li><strong>withdraw</strong>: every click {@link ItemGateRules#withdrawn} reads as taking from
 *       a container (direct click, shift-click, number key and off-hand swap, collect-to-cursor,
 *       drop out of the container), a click that takes an item out of a bundle, a crafting or
 *       workstation result, a trade offer, an armour stand's equipment, a framed item and an
 *       Allay's held item.</li>
 *   <li><strong>use</strong>: a right click with the item in either hand, a right click on an
 *       entity with it other than a merchant or a vehicle, hitting an entity or breaking a block with it in the main hand, and
 *       equipping it by click, drag or dispenser.</li>
 * </ul>
 *
 * <p>A drag is only checked where it reaches an armour slot. Spreading the cursor over slots puts
 * items down and takes nothing; the stack on the cursor was checked when it was picked up.
 *
 * <h2>Nested storage</h2>
 *
 * Pickup and withdrawal read inside the item, to {@link CustomItemReader#MAX_NESTING} levels of
 * bundles and container items, so a shulker box holding a protected item is refused as a whole.
 * Unrelated items sharing a container with it stay accessible, because each click names one stack.
 * Use reads only the item itself: holding a box is not using what is in it.
 *
 * <h2>What is never refused</h2>
 *
 * <ul>
 *   <li>Automation. Hoppers, droppers, Allays collecting off the ground and every other move with
 *       no acting player are left alone; the gate applies where a player finally picks the item up
 *       or takes it out.</li>
 *   <li>Getting rid of an item. Dropping it, depositing it in a container or bundle, handing it to
 *       an Allay or putting it in a frame are never refused, so a player who loses the permission
 *       can always part with what they hold. Nothing here deletes or moves an item.</li>
 * </ul>
 *
 * <h2>Bypass</h2>
 *
 * Only {@link CustomItemReader#BYPASS_PERMISSION}. A temporary {@code /asr bypass} grant and
 * {@code antispeedrun.bypass.items} do not waive these rules, because they are permission gates
 * rather than progression.
 *
 * <h2>Folia</h2>
 *
 * As for {@link ItemProgressionListener}: every handler is a single-player or single-entity event,
 * called on the region that owns that player or entity, so the permission check, the item reads and
 * the message are legal inline. Nothing is scheduled and nothing crosses a region.
 */
public final class CustomItemGateListener implements Listener {

    private final AntiSpeedrunPlugin plugin;

    /**
     * When each player was last told about each rule and action, throttled by
     * {@code item-progression.feedback-cooldown-seconds} as the item gate is. Registered with the
     * player state registry so quit cleanup happens without this class.
     */
    private final PlayerStateMap<Map<String, Long>> lastFeedback;

    public CustomItemGateListener(AntiSpeedrunPlugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.lastFeedback = plugin.playerState().register("custom-gate-feedback");
    }

    /** The reader for the live configuration; {@link CustomItemReader#isEmpty()} when nothing is gated. */
    private CustomItemReader reader() {
        return CustomItemReader.forGates(plugin.configuration().customGates());
    }

    // -------------------------------------------------------------------------------------------
    // pickup
    // -------------------------------------------------------------------------------------------

    /**
     * A player walking over a protected item. Refused pickups get the item gate's pickup delay, so
     * a player standing on the item does not re-run the check twenty times a second.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAttemptPickup(PlayerAttemptPickupItemEvent event) {
        CustomItemReader reader = reader();
        if (reader.isEmpty()) {
            return;
        }
        ItemStack stack = event.getItem().getItemStack();
        if (refuseNested(reader, event.getPlayer(), stack, Restriction.PICKUP, event)) {
            event.getItem().setPickupDelay(ItemProgressionListener.REFUSED_PICKUP_DELAY_TICKS);
        }
    }

    /**
     * A player collecting a stuck arrow or trident, which raises its own event rather than the
     * ground pickup above. Cancelling leaves the projectile where it is.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPickupProjectile(PlayerPickupArrowEvent event) {
        CustomItemReader reader = reader();
        if (!reader.isEmpty()) {
            refuseNested(reader, event.getPlayer(), event.getArrow().getItemStack(), Restriction.PICKUP, event);
        }
    }

    // -------------------------------------------------------------------------------------------
    // withdraw and equip, by click
    // -------------------------------------------------------------------------------------------

    /**
     * Any click that takes a stack out of a container, out of a bundle, out of a result slot, or
     * puts one into an armour slot.
     *
     * <p>Equipping is checked first, because a click that equips from the player's own inventory is
     * never a withdrawal. Then the bundle, before the pass-through views are set aside, since the
     * player's own inventory screen is one of them. In those views only the result slot is a
     * withdrawal: it is the one slot whose item was not the player's before the click.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        CustomItemReader reader = reader();
        if (reader.isEmpty()) {
            return;
        }
        ItemStack equipped = equippedBy(event, player);
        if (equipped != null && refuse(reader, player, equipped, Restriction.USE, event)) {
            return;
        }
        ItemStack bundle = switch (InventoryGestures.bundleSource(event.getAction())) {
            case CLICKED_SLOT -> event.getCurrentItem();
            case CURSOR -> event.getCursor();
            case NONE -> null;
        };
        if (bundle != null && refuseBundle(reader, player, bundle, event)) {
            return;
        }

        InventoryType topType = event.getView().getTopInventory().getType();
        boolean passThrough = ItemProgressionListener.PASS_THROUGH_VIEWS.contains(topType);
        if (passThrough && event.getSlotType() != SlotType.RESULT) {
            return;
        }
        int rawSlot = event.getRawSlot();
        boolean clickedTop = rawSlot >= 0 && rawSlot < event.getView().getTopInventory().getSize();
        ItemGateRules.Gesture gesture = InventoryGestures.of(event.getAction(), event.getClick());
        if (passThrough && gesture == ItemGateRules.Gesture.COLLECT_TO_CURSOR) {
            // A double-click on a result slot gathers nothing from it.
            return;
        }
        ItemStack moving = switch (ItemGateRules.withdrawn(gesture, clickedTop)) {
            case CLICKED_SLOT -> event.getCurrentItem();
            case CURSOR -> event.getCursor();
            case NONE -> null;
        };
        if (moving != null) {
            refuseNested(reader, player, moving, Restriction.WITHDRAW, event);
        }
    }

    /** Which stack, if any, this click puts into one of the player's armour slots. */
    private static ItemStack equippedBy(InventoryClickEvent event, Player player) {
        PlayerInventory inventory = player.getInventory();
        ItemStack clicked = event.getCurrentItem();
        boolean ownView = event.getView().getTopInventory().getType() == InventoryType.CRAFTING;
        boolean fromOwn = event.getClickedInventory() == inventory;
        boolean slotEmpty = event.isShiftClick() && ownView && fromOwn && armorSlotEmpty(inventory, clicked);
        return switch (TrimLockRules.equipSource(event.getSlotType(), event.getAction(), event.getClick(),
                ownView, fromOwn, slotEmpty)) {
            case CURSOR -> event.getCursor();
            case CLICKED -> clicked;
            case HOTBAR -> event.getHotbarButton() >= 0 ? inventory.getItem(event.getHotbarButton()) : null;
            case OFF_HAND -> inventory.getItemInOffHand();
            case NONE -> null;
        };
    }

    /**
     * Whether the armour slot {@code item} would be shift-clicked into is empty. The slot comes
     * from the item's {@code equippable} component when it has one, which is how a custom item
     * becomes wearable, and from its material otherwise.
     */
    private static boolean armorSlotEmpty(PlayerInventory inventory, ItemStack item) {
        if (item == null || item.isEmpty()) {
            return false;
        }
        Equippable equippable = item.hasItemMeta() ? item.getData(DataComponentTypes.EQUIPPABLE) : null;
        EquipmentSlot slot = equippable != null ? equippable.slot() : item.getType().getEquipmentSlot();
        if (!slot.isArmor()) {
            return false;
        }
        ItemStack worn = inventory.getItem(slot);
        return worn == null || worn.isEmpty();
    }

    /** A protected stack dragged across an armour slot. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEquipDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        CustomItemReader reader = reader();
        if (reader.isEmpty()) {
            return;
        }
        for (int raw : event.getRawSlots()) {
            if (event.getView().getSlotType(raw) == SlotType.ARMOR) {
                refuse(reader, player, event.getOldCursor(), Restriction.USE, event);
                return;
            }
        }
    }

    /**
     * Refuses an item clicked out of {@code bundle} when any stack in it is protected.
     *
     * <p>Since 1.21.2 the client picks which stack leaves a bundle and the API does not say, so
     * every stack is read, as the item gate does. The bundle itself is not: a player who keeps a
     * protected bundle after losing the permission may still empty the other items out of it.
     */
    private boolean refuseBundle(CustomItemReader reader, Player player, ItemStack bundle, Cancellable event) {
        if (!bundle.hasItemMeta()) {
            return false;
        }
        BundleContents contents = bundle.getData(DataComponentTypes.BUNDLE_CONTENTS);
        if (contents == null) {
            return false;
        }
        for (ItemStack inside : contents.contents()) {
            if (refuseNested(reader, player, inside, Restriction.WITHDRAW, event)) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------------------------
    // withdraw, by other routes
    // -------------------------------------------------------------------------------------------

    /** A trade offer whose result is protected. Refusing the selection keeps the result slot empty. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTradeSelect(TradeSelectEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        CustomItemReader reader = reader();
        if (reader.isEmpty()) {
            return;
        }
        List<MerchantRecipe> recipes = event.getMerchant().getRecipes();
        int index = event.getIndex();
        if (index >= 0 && index < recipes.size()) {
            refuseNested(reader, player, recipes.get(index).getResult(), Restriction.WITHDRAW, event);
        }
    }

    /** Taking what an armour stand wears or holds. What the player hands over is never checked. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStandManipulate(PlayerArmorStandManipulateEvent event) {
        CustomItemReader reader = reader();
        if (!reader.isEmpty()) {
            refuseNested(reader, event.getPlayer(), event.getArmorStandItem(), Restriction.WITHDRAW, event);
        }
    }

    /** Knocking a protected item out of a frame. Placing and rotating are left alone. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onItemFrameChange(PlayerItemFrameChangeEvent event) {
        if (event.getAction() != ItemFrameChangeAction.REMOVE) {
            return;
        }
        CustomItemReader reader = reader();
        if (!reader.isEmpty()) {
            refuseNested(reader, event.getPlayer(), event.getItemStack(), Restriction.WITHDRAW, event);
        }
    }

    /**
     * A right click on an entity. An Allay handing back what it holds is a withdrawal; handing an
     * item to an Allay or putting one in a frame is parting with it and is allowed; anything else
     * with a protected item in the clicking hand is a use.
     *
     * <p>Merchants and vehicles are left alone. The event has no item-only denial, so cancelling it
     * would also stop trading, mounting a boat, minecart or horse, and opening a chest minecart,
     * none of which uses the item in hand.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        CustomItemReader reader = reader();
        if (reader.isEmpty()) {
            return;
        }
        Player player = event.getPlayer();
        ItemStack held = player.getInventory().getItem(event.getHand());
        if (event.getRightClicked() instanceof Allay allay) {
            EntityEquipment equipment = allay.getEquipment();
            ItemStack carried = equipment == null ? null : equipment.getItemInMainHand();
            boolean returned = AllayHandoffRules.transfer(carried == null || carried.isEmpty(),
                    held == null || held.isEmpty(), event.getHand() == EquipmentSlot.HAND)
                    == AllayHandoffRules.Transfer.RETURNED;
            if (returned) {
                refuseNested(reader, player, carried, Restriction.WITHDRAW, event);
            }
            return;
        }
        Entity clicked = event.getRightClicked();
        if (!(clicked instanceof ItemFrame || clicked instanceof Merchant || clicked instanceof Vehicle)) {
            refuse(reader, player, held, Restriction.USE, event);
        }
    }

    // -------------------------------------------------------------------------------------------
    // use
    // -------------------------------------------------------------------------------------------

    /**
     * A right click with a protected item in either hand.
     *
     * <p>{@code LOWEST}, so a plugin that gives the item its ability sees the use already denied.
     * Not {@code ignoreCancelled}: a right click in the air arrives with the block interaction
     * already denied. Only the item use is denied, so a door or a chest still opens. A block item
     * clicked against a block is a placement, which {@link CustomGateRules#rightClickIsUse} leaves
     * to the {@code place} restriction.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onUse(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        ItemStack item = event.getItem();
        if (item == null || event.useItemInHand() == Event.Result.DENY) {
            return;
        }
        CustomItemReader reader = reader();
        if (reader.isEmpty() || !CustomGateRules.rightClickIsUse(
                action == Action.RIGHT_CLICK_BLOCK, item.getType().isBlock())) {
            return;
        }
        refuse(reader, event.getPlayer(), item, Restriction.USE, new ItemProgressionListener.ItemUseDenial(event));
    }

    /**
     * Hitting an entity with a protected item in the main hand. Only a melee hit or its sweep: thorns
     * also names the wearer as the damager, and reflecting damage is not using what they hold.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player player)
                || !CustomGateRules.isSwing(event.getCause() == DamageCause.ENTITY_ATTACK,
                        event.getCause() == DamageCause.ENTITY_SWEEP_ATTACK)) {
            return;
        }
        CustomItemReader reader = reader();
        if (!reader.isEmpty()) {
            refuse(reader, player, player.getInventory().getItemInMainHand(), Restriction.USE, event);
        }
    }

    /** Breaking a block with a protected item in the main hand. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreakWith(BlockBreakEvent event) {
        CustomItemReader reader = reader();
        if (!reader.isEmpty()) {
            Player player = event.getPlayer();
            refuse(reader, player, player.getInventory().getItemInMainHand(), Restriction.USE, event);
        }
    }

    /**
     * A dispenser firing a protected item onto a player. Cancelling may make the dispenser drop
     * the item instead, where the pickup restriction applies. Other entities are not gated.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDispenseArmor(BlockDispenseArmorEvent event) {
        if (!(event.getTargetEntity() instanceof Player player)) {
            return;
        }
        CustomItemReader reader = reader();
        if (!reader.isEmpty()) {
            refuse(reader, player, event.getItem(), Restriction.USE, event);
        }
    }

    // -------------------------------------------------------------------------------------------
    // Shared
    // -------------------------------------------------------------------------------------------

    /** Refuses {@code action} on {@code item} alone. */
    private boolean refuse(CustomItemReader reader, Player player, ItemStack item, Restriction action,
                           Cancellable event) {
        return refused(player, item, reader.refusal(player, item, action), action, event);
    }

    /** Refuses {@code action} on {@code item} or anything stored in it. */
    private boolean refuseNested(CustomItemReader reader, Player player, ItemStack item, Restriction action,
                                 Cancellable event) {
        return refused(player, item, reader.nestedRefusal(player, item, action), action, event);
    }

    private boolean refused(Player player, ItemStack item, CustomGates.Rule rule, Restriction action,
                            Cancellable event) {
        if (rule == null) {
            return false;
        }
        event.setCancelled(true);
        tell(player, item, rule, action);
        return true;
    }

    /**
     * The configured rejection on the action bar, at most once per cooldown for each rule and
     * action. {@code {ITEM}} names the stack the player tried to move, which for a container is
     * the container rather than the protected item inside it.
     */
    private void tell(Player player, ItemStack item, CustomGates.Rule rule, Restriction action) {
        var config = plugin.configuration();
        long now = System.currentTimeMillis();
        Map<String, Long> perRule = lastFeedback.computeIfAbsent(
                player.getUniqueId(), id -> new ConcurrentHashMap<>(4));
        String key = CustomGateRules.feedbackKey(rule, action);
        long cooldownMillis = config.itemProgression().feedbackCooldownSeconds() * 1_000L;
        if (!ItemGateRules.shouldNotify(now, perRule.getOrDefault(key, 0L), cooldownMillis)) {
            return;
        }
        perRule.put(key, now);
        String line = CustomGateRules.rejection(config.customGates().rejectionMessage(), action);
        player.sendActionBar(MiniMessage.miniMessage().deserialize(line,
                Placeholder.component(CustomGateRules.ITEM_TAG, item.effectiveName())));
    }
}
