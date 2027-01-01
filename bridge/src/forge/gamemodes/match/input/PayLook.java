package forge.gamemodes.match.input;

import forge.game.spellability.SpellAbility;

/**
 * What a payment prompt is for, which only its own package may see: a spell or
 * ability being cast, or something one may pay for while another resolves.
 */
public final class PayLook {
    private PayLook() {
    }

    /** What is being paid for, or null when this is no payment. */
    public static SpellAbility paying(final Input in) {
        return in instanceof InputPayMana p ? p.saPaidFor : null;
    }

    /** Is not paying an answer of its own ("you may pay"), rather than taking a cast back? */
    public static boolean optional(final Input in) {
        return in instanceof InputPayMana p && p.effect && !p.mandatory;
    }

    /** What is still to pay. */
    public static String cost(final Input in) {
        return in instanceof InputPayMana p && p.manaCost != null ? p.manaCost.toString(false, p.player.getManaPool()) : "";
    }
}
