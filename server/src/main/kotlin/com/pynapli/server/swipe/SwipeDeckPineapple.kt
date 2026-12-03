package com.pynapli.server.swipe

/**
 * S2-3b, the disclosed exception to "likes never change the deck" (founder decision 2026-12-02, "what
 * would Tinder do": Tinder's Super Like model). A live Pineapple Like puts its sender at the FRONT of
 * the recipient's Swipe deck, openly marked: the card carries `pineappleLike` and the note. The sender
 * chose to be seen, so nothing hidden is revealed; every plan sees it, Free included. Ordinary likes
 * still never touch the deck (SWIPE_IMPLEMENTATION_SPEC "Ranking (S2-3)").
 *
 *  - Who: a live Pineapple Like on the viewer (not rewound or retired; a Travel-mode one only while
 *    its trip is active or within 24 h after, as for a match), from a candidate the rank deals on the
 *    viewer's OWN filters and radius (rung 0). It passes every eligibility rule and exclusion the deck
 *    applies, because it is looked up only among the rank's candidates (JdbcSwipeDeckRankSql).
 *  - Where: the newest [FRONT_MAX] undealt Pineapple cards open each page (SwipeDeckPlacement); any
 *    other Pineapple card keeps its natural place, still badged. A card that is both boosted and a
 *    Pineapple card counts as a Pineapple card. Recomputed on every page from live data for the ids
 *    that page ranks (a stored-order page sees no new sender until the next whole-radius rank), so a
 *    rewound Pineapple Like loses its badge and its place from the next page on, and the session's
 *    dealt cards are excluded as always (never dealt twice, never skipped). A sender stored only for
 *    their Pineapple Like, past the order window, is dealt from the stored order only as a front card;
 *    once rewound it waits for a whole-radius rank to place it naturally (SwipeDeckNaturalOrder).
 *  - Never on a Psync deck (the shared couple deck): no lookup, no badge, no front placement.
 */
internal object SwipeDeckPineapple {
    /** At most this many Pineapple cards open a page. */
    const val FRONT_MAX: Int = 3

    /**
     * Live Pineapple Likes read per rank, newest first, among the rank's candidates. Pineapple Likes are
     * scarce inventory, so this is far above what one member receives and still unseen.
     */
    const val LOOKUP_LIMIT: Int = 100
}
