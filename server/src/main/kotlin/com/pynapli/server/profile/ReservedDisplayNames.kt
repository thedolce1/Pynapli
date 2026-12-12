package com.pynapli.server.profile

import java.text.Normalizer
import java.util.Locale

/**
 * Display names a member can't choose (TRUST_AND_SAFETY_SPEC "Photo pre-screening", placeholder
 * name): the "New member" placeholder shown for a profile without a name, names that pass for
 * Pynapli staff, and bare staff words. Existing members who already carry such a name are not
 * migrated; the check runs when a name is set.
 *
 * Matching is on a letters-only skeleton so look-alike spellings can't get round it:
 * NFKC (fullwidth, ligatures) -> drop format/zero-width characters -> any Unicode whitespace is a
 * space -> lowercase with [Locale.ROOT] -> strip diacritics -> fold common Cyrillic/Greek/Latin
 * confusables to Latin -> keep letters only. "New member!" with a no-break space, "New member"
 * with a zero-width space inside, "New member" spelt with Cyrillic U+0435 for the e, and
 * "New member 2" all become "newmember". Small capitals fold to their letters, and a second reading folds
 * digits that pass for letters (0 o, 1 l or i, 3 e, 4 a, 5 s, 7 t).
 */
internal fun String.isReservedDisplayName(): Boolean {
    // Two readings (SEC-5 review #5): digits dropped ("Admin1", "New member 3") and digits folded to the
    // letters they pass for ("Pynap1i Supp0rt"), where 1 may stand for l or for i at each place.
    val dropped = displayNameSkeleton(this)
    val folded = displayNameSkeleton(this, foldDigits = true)
    return isReservedSkeleton(dropped) || isReservedSkeleton(folded)
}

private fun isReservedSkeleton(skeleton: String): Boolean {
    if (skeleton.isEmpty()) return false
    if (RESERVED_SKELETONS.any { skeleton.wildcardEquals(it) } || STAFF_WORDS.any { skeleton.wildcardEquals(it) }) return true
    return skeleton.wildcardContains(BRAND) && STAFF_WORDS.any { skeleton.wildcardContains(it) }
}

/** [DIGIT_ONE_WILDCARD] in the skeleton matches an l or an i in [word]; every other letter only itself. */
private fun String.wildcardMatchesAt(
    offset: Int,
    word: String,
): Boolean =
    word.indices.all { i ->
        val c = this[offset + i]
        c == word[i] || (c == DIGIT_ONE_WILDCARD && (word[i] == 'l' || word[i] == 'i'))
    }

private fun String.wildcardEquals(word: String): Boolean = length == word.length && wildcardMatchesAt(0, word)

private fun String.wildcardContains(word: String): Boolean = (0..length - word.length).any { wildcardMatchesAt(it, word) }

/**
 * SEC-5 review #11: the invisible direction marks RTL keyboards and copy-paste insert on their own (LRM,
 * RLM, ALM). They can't reorder text, so they are removed from the name rather than refused: an Arabic,
 * Hebrew or Persian member's name saves as typed, minus marks nobody sees.
 */
internal fun stripDisplayNameDirectionMarks(name: String): String = name.filterNot { it in DIRECTION_MARKS }

/**
 * SEC-5 (#27, review #15): a display name may not carry characters that are invisible or reshape the
 * line: control characters (Cc: newlines, tabs, ...), line and paragraph separators (Zl, Zp: U+2028,
 * U+2029 break a tile or a push into two lines), and invisible format characters (Cf), which include
 * the bidi embeddings, overrides and isolates (U+202A-U+202E, U+2066-U+2069: a right-to-left override
 * before "nimda" renders as "admin"), zero-width spaces, soft hyphens and invisible operators. Allowed:
 * the zero-width joiner and non-joiner (emoji sequences, Persian and Indic typing). The direction marks
 * are stripped first ([stripDisplayNameDirectionMarks]); any left here are refused. Code points, not
 * chars, so a supplementary-plane format character (tags) can't slip through as two surrogates.
 */
internal fun String.hasDisplayNameControlCharacters(): Boolean {
    // Tag characters are allowed only in a run that follows the black flag (U+1F3F4), which is how the
    // England, Scotland and Wales flag emoji are spelled; a lone or misplaced tag stays refused.
    var inFlagTagRun = false
    for (codePoint in codePoints().toArray()) {
        val isTag = codePoint in TAG_CODE_POINTS
        val refused =
            when (Character.getType(codePoint)) {
                Character.CONTROL.toInt(),
                Character.LINE_SEPARATOR.toInt(),
                Character.PARAGRAPH_SEPARATOR.toInt(),
                -> true
                Character.FORMAT.toInt() -> codePoint !in ALLOWED_FORMAT_CODE_POINTS && !(isTag && inFlagTagRun)
                else -> false
            }
        if (refused) return true
        inFlagTagRun = codePoint == BLACK_FLAG_CODE_POINT || (isTag && inFlagTagRun && codePoint != CANCEL_TAG_CODE_POINT)
    }
    return false
}

private const val BLACK_FLAG_CODE_POINT = 0x1F3F4
private const val CANCEL_TAG_CODE_POINT = 0xE007F
private val TAG_CODE_POINTS = 0xE0020..0xE007F

internal fun displayNameSkeleton(
    name: String,
    foldDigits: Boolean = false,
): String {
    val compatible = Normalizer.normalize(name, Normalizer.Form.NFKC)
    val visible =
        buildString {
            compatible.forEach { char ->
                when {
                    Character.getType(char) == Character.FORMAT.toInt() -> Unit
                    char in ZERO_WIDTH || char in BIDI_CONTROLS -> Unit
                    Character.isWhitespace(char) || Character.isSpaceChar(char) -> append(' ')
                    else -> append(char)
                }
            }
        }
    val lower = visible.lowercase(Locale.ROOT)
    // Strip diacritics: decompose, then drop combining marks.
    val bare =
        Normalizer
            .normalize(lower, Normalizer.Form.NFD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
    return bare
        .map { char -> (if (foldDigits) DIGIT_LOOKALIKES[char] else null) ?: CONFUSABLES[char] ?: char }
        .filter { it in 'a'..'z' || (foldDigits && it == DIGIT_ONE_WILDCARD) }
        .joinToString("")
}

private const val BRAND = "pynapli"

private val STAFF_WORDS = setOf("support", "team", "admin", "moderator", "staff", "official")

private val RESERVED_SKELETONS = setOf("newmember", BRAND, "pynapliuser")

// Zero-width space/non-joiner/joiner, word joiner, BOM, Mongolian vowel separator.
private val ZERO_WIDTH = setOf(0x200B, 0x200C, 0x200D, 0x2060, 0xFEFF, 0x180E).map { Char(it) }.toSet()

// Bidi controls: LRM/RLM, ALM, the embeddings/overrides U+202A-U+202E and the isolates U+2066-U+2069.
private val BIDI_CONTROLS: Set<Char> =
    (listOf(0x200E, 0x200F, 0x061C) + (0x202A..0x202E) + (0x2066..0x2069)).map { Char(it) }.toSet()

// LRM, RLM, ALM: stripped from a name, never refused (SEC-5 review #11).
private val DIRECTION_MARKS: Set<Char> = listOf(0x200E, 0x200F, 0x061C).map { Char(it) }.toSet()

// Zero-width non-joiner and joiner: the only format characters a name may keep.
private val ALLOWED_FORMAT_CODE_POINTS: Set<Int> = setOf(0x200C, 0x200D)

// In a digit-folded skeleton "1" stands for l or i; it never equals a letter, so it is kept as itself.
private const val DIGIT_ONE_WILDCARD = '1'

// Digits that pass for letters (SEC-5 review #5). NFKC has already turned fullwidth and styled digits to ASCII.
private val DIGIT_LOOKALIKES: Map<Char, Char> = mapOf('0' to 'o', '3' to 'e', '4' to 'a', '5' to 's', '7' to 't')

// Lowercase look-alikes of Latin letters (Unicode confusables, the common subset).
private val CONFUSABLES: Map<Char, Char> =
    mapOf(
        // Cyrillic
        'а' to 'a',
        'в' to 'b',
        'е' to 'e',
        'ё' to 'e',
        'к' to 'k',
        'м' to 'm',
        'н' to 'h',
        'о' to 'o',
        'р' to 'p',
        'с' to 'c',
        'т' to 't',
        'у' to 'y',
        'х' to 'x',
        'і' to 'i',
        'ї' to 'i',
        'ј' to 'j',
        'ѕ' to 's',
        'ԁ' to 'd',
        'ԛ' to 'q',
        'ԝ' to 'w',
        'һ' to 'h',
        'ո' to 'n',
        // Greek
        'α' to 'a',
        'β' to 'b',
        'ε' to 'e',
        'η' to 'n',
        'ι' to 'i',
        'κ' to 'k',
        'μ' to 'u',
        'ν' to 'v',
        'ο' to 'o',
        'ρ' to 'p',
        'τ' to 't',
        'υ' to 'u',
        'χ' to 'x',
        'ω' to 'w',
        'ς' to 's',
        // Latin look-alikes
        'ı' to 'i',
        'ł' to 'l',
        'ø' to 'o',
        'đ' to 'd',
        'ħ' to 'h',
        'ŀ' to 'l',
        'ɑ' to 'a',
        'ɡ' to 'g',
        // Small capitals (SEC-5 review #5): no NFKC decomposition, so "ᴘʏɴᴀᴘʟɪ ᴀᴅᴍɪɴ" read as nothing.
        // Latin has no small capital x.
        '\u1D00' to 'a',
        '\u0299' to 'b',
        '\u1D04' to 'c',
        '\u1D05' to 'd',
        '\u1D07' to 'e',
        '\uA730' to 'f',
        '\u0262' to 'g',
        '\u029C' to 'h',
        '\u026A' to 'i',
        '\u1D0A' to 'j',
        '\u1D0B' to 'k',
        '\u029F' to 'l',
        '\u1D0D' to 'm',
        '\u0274' to 'n',
        '\u1D0F' to 'o',
        '\u1D18' to 'p',
        '\uA7AF' to 'q',
        '\u0280' to 'r',
        '\uA731' to 's',
        '\u1D1B' to 't',
        '\u1D1C' to 'u',
        '\u1D20' to 'v',
        '\u1D21' to 'w',
        '\u028F' to 'y',
        '\u1D22' to 'z',
    )
