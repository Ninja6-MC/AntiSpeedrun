package com.ninja6.antispeedrun.listeners;

import java.util.Objects;

import com.ninja6.antispeedrun.config.CustomGates;
import com.ninja6.antispeedrun.config.CustomGates.Restriction;

/**
 * The decisions behind {@link CustomItemGateListener} that need no server: which right click counts
 * as a use, what the refusal says, and what its feedback is throttled under.
 *
 * <p>Which stack an inventory click moves is not decided here. That is
 * {@link ItemGateRules#withdrawn} and {@link TrimLockRules#equipSource}, shared with the item gate
 * and the trim lock, so the three gates agree on what a click does.
 */
public final class CustomGateRules {

    /** What {@code {ITEM}} becomes in the template: a tag the listener resolves to the item's name. */
    public static final String ITEM_TAG = "item";

    private CustomGateRules() {
    }

    /** The words {@code {ACTION}} stands for in the rejection message. */
    public static String verb(Restriction action) {
        return switch (Objects.requireNonNull(action, "action")) {
            case PICKUP -> "pick up";
            case WITHDRAW -> "take";
            case USE -> "use";
            case PLACE -> "place";
            case BREAK -> "break";
        };
    }

    /**
     * {@code template} with {@code {ACTION}} filled in and {@code {ITEM}} turned into the
     * {@code <item>} tag. The item's name is resolved as a component rather than spliced into the
     * text, so a name containing MiniMessage tags is shown as written and cannot restyle the line.
     */
    public static String rejection(String template, Restriction action) {
        return template.replace("{ACTION}", verb(action)).replace("{ITEM}", "<" + ITEM_TAG + ">");
    }

    /**
     * What a refusal is throttled under for one player: the rule and the action. Being refused a
     * pickup and then, a moment later, the use of a different item is two pieces of news.
     */
    public static String feedbackKey(CustomGates.Rule rule, Restriction action) {
        return rule.id() + "/" + action.configName();
    }

    /**
     * Whether a right click with an item counts as using it.
     *
     * <p>A block item clicked against a block is being placed, which the {@code place} restriction
     * governs, so it is not also refused as a use. Everything else is a use: eating, drinking,
     * throwing, drawing a bow, emptying a bucket, putting armour on, and any right-click ability
     * another plugin hangs on the item.
     *
     * @param clickedBlock whether the click landed on a block rather than in the air
     * @param blockItem    whether the item is one that places a block
     */
    public static boolean rightClickIsUse(boolean clickedBlock, boolean blockItem) {
        return !(clickedBlock && blockItem);
    }

    /**
     * Whether damage a player dealt was a swing of what they hold: a melee hit or its sweep. Thorns
     * also names the wearer as the damager and is not a swing.
     */
    public static boolean isSwing(boolean meleeHit, boolean sweep) {
        return meleeHit || sweep;
    }
}
