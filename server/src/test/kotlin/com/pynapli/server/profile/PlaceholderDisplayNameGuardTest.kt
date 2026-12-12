package com.pynapli.server.profile

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Section 4: a profile without a display name reads "New member" everywhere. The old branded
 * "Pynapli User" fallback looked like a fake account, so no source may bring it back.
 * (Gradle runs server tests from the server module directory.)
 */
class PlaceholderDisplayNameGuardTest {
    @Test
    fun theBrandedPlaceholderNameIsGone() {
        val roots = listOf(File("src/main"), File("../composeApp/src"), File("../shared/src"))
        assertTrue(roots.first().isDirectory, "run from the server module directory")
        val offenders =
            roots
                .filter { it.isDirectory }
                .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "sql") }.toList() }
                .filter { file -> file.readText().contains("Pynapli User") }
                .map { it.path }
        assertEquals(emptyList(), offenders)
    }

    @Test
    fun membersCannotChooseThePlaceholderOrAStaffName() {
        for (name in listOf("New member", "  new   MEMBER ", "Pynapli", "Pynapli Support", "Moderator")) {
            val error =
                kotlin.test.assertFailsWith<ProfileException>(name) {
                    com.pynapli.shared.network.dto
                        .UpdateProfileRequestDto(displayName = name)
                        .toProfileUpdate(java.time.Clock.systemUTC())
                }
            assertEquals("DISPLAY_NAME_RESERVED", error.code)
        }
        assertTrue(!"New members club".isReservedDisplayName())
        assertTrue(!"Maya".isReservedDisplayName())
    }

    @Test
    fun lookAlikeSpellingsOfReservedNamesAreCaught() {
        val reserved =
            listOf(
                "New${NBSP}member", // no-break space
                "New${EM_SPACE}member", // em space
                "N${ZWSP}ew mem${ZWJ}ber", // zero-width space / joiner
                "N${CYRILLIC_E}w member", // Cyrillic e (U+0435)
                "New m${CYRILLIC_E}mb${CYRILLIC_E}r", // Cyrillic e twice
                "New-Member!", // punctuation
                "New member 2", // suffix
                "new_member_", // underscores
                "$FULLWIDTH_NEW member", // fullwidth "New"
                "Nèw member", // diacritic
                "Pynapli Support Team",
                "Official Pynapli",
                "pynapli_admin",
                "P${CYRILLIC_U}napli Staff", // Cyrillic u (U+0443)
                "${GREEK_RHO}ynapli team", // Greek capital Rho (U+03A1)
                "Admin",
                "admin2",
                "Moderator.",
                "Staff",
                "Official",
                "Support",
                "Team",
                "Pynapli",
                "Pynapli User",
            )
        for (name in reserved) {
            assertTrue(name.isReservedDisplayName(), "expected reserved: $name -> ${displayNameSkeleton(name)}")
        }

        val allowed = listOf("Maya", "Alex & Sam", "Supporter of jazz", "Teamwork Tom", "Steam", "Adminton", "New York", "Membership", "Élodie", "Дмитрий")
        for (name in allowed) {
            assertTrue(!name.isReservedDisplayName(), "expected allowed: $name -> ${displayNameSkeleton(name)}")
        }
    }

    @Test
    fun bidiAndControlCharactersInADisplayNameAreRefused() {
        // SEC-5 (#27): "RLO + nimda" renders as "admin"; refused outright, as are newlines and other bidi controls.
        val refused =
            listOf(
                "${RLO}nimda",
                "Pynapli ${RLO}troppus",
                "Ma${RLI}ya$PDI",
                "Maya${Char(0x202A)}x",
                "Maya\nSupport",
                "Maya\tx",
                // SEC-5 review #15: line and paragraph separators and other invisible format characters.
                "Anna${Char(0x2028)}Verified couple",
                "Anna${Char(0x2029)}x",
                "Ma${ZWSP}ya",
                "Ma${Char(0x00AD)}ya",
                "Maya${Char(0x2062)}x",
                "Maya${Char(0xFEFF)}",
                // A supplementary-plane format character (a tag), checked as one code point.
                "Maya${String(Character.toChars(0xE0041))}",
            )
        for (name in refused) {
            assertTrue(name.hasDisplayNameControlCharacters(), "expected refused: ${name.map { it.code }}")
            val error =
                kotlin.test.assertFailsWith<ProfileException>(name) {
                    com.pynapli.shared.network.dto
                        .UpdateProfileRequestDto(displayName = name)
                        .toProfileUpdate(java.time.Clock.systemUTC())
                }
            assertEquals(DISPLAY_NAME_INVALID_CHARACTERS, error.code)
        }
        // The skeleton ignores bidi controls too, so the letters still match where they are in order.
        assertTrue("Ad${RLO}min".isReservedDisplayName())
        // Emoji ZWJ sequences and ordinary names stay allowed.
        for (name in listOf("Maya", "Alex & Sam", "Élodie", "Дмитрий", "Sam ${Char(0x2764)}${Char(0xFE0F)}", "Sam $FAMILY_EMOJI", "Mi${ZWNJ}na")) {
            assertTrue(!name.hasDisplayNameControlCharacters(), "expected allowed: $name")
        }
        // The England flag is the black flag followed by tag characters ("gbeng") and a cancel tag: allowed.
        val englandFlag = String(intArrayOf(0x1F3F4, 0xE0067, 0xE0062, 0xE0065, 0xE006E, 0xE0067, 0xE007F), 0, 7)
        assertTrue(!"Sam $englandFlag".hasDisplayNameControlCharacters())
        // A tag run after the cancel tag, or tags with no flag before them, stay refused.
        assertTrue("Sam $englandFlag${String(Character.toChars(0xE0041))}".hasDisplayNameControlCharacters())
    }

    @Test
    fun directionMarksAreStrippedNotRefused() {
        // SEC-5 review #11: RTL keyboards insert LRM/RLM/ALM themselves; the name saves without them.
        for (name in listOf("Maya$LRM", "${RLM}Dana", "Ali${ALM}a", "$LRM$RLM Noor $ALM")) {
            val update =
                com.pynapli.shared.network.dto
                    .UpdateProfileRequestDto(displayName = name)
                    .toProfileUpdate(java.time.Clock.systemUTC())
            val stored = assertNotNull(update.displayName)
            assertTrue(stored.none { it == LRM || it == RLM || it == ALM }, "stripped: ${stored.map { it.code }}")
            assertEquals(name.filterNot { it == LRM || it == RLM || it == ALM }.trim(), stored)
        }
        // Marks alone are no name: still too short.
        val error =
            kotlin.test.assertFailsWith<ProfileException> {
                com.pynapli.shared.network.dto
                    .UpdateProfileRequestDto(displayName = "A$LRM$RLM")
                    .toProfileUpdate(java.time.Clock.systemUTC())
            }
        assertEquals("INVALID_DISPLAY_NAME", error.code)
    }

    @Test
    fun aStoredNameReSentUnchangedIsNotRecheckedButAChangedOneIs() {
        // A name set before a rule existed never blocks an unrelated profile save; a new name is checked.
        val legacy = "Ma${ZWSP}ya"
        val kept =
            com.pynapli.shared.network.dto
                .UpdateProfileRequestDto(displayName = legacy, bio = "Hi")
                .toProfileUpdate(java.time.Clock.systemUTC(), storedDisplayName = legacy)
        assertEquals(legacy, kept.displayName)
        val error =
            kotlin.test.assertFailsWith<ProfileException> {
                com.pynapli.shared.network.dto
                    .UpdateProfileRequestDto(displayName = legacy)
                    .toProfileUpdate(java.time.Clock.systemUTC(), storedDisplayName = "Maya")
            }
        assertEquals(DISPLAY_NAME_INVALID_CHARACTERS, error.code)
    }

    @Test
    fun digitSwapsAndSmallCapitalsOfStaffNamesAreCaught() {
        // SEC-5 review #5.
        val reserved =
            listOf(
                "Pynapl1 Supp0rt",
                "Pynap1i Adm1n",
                "PYNAPL1 5UPP0RT",
                "Pyn4pli 5t4ff",
                "Pynapli Moder4t0r",
                "4dmin",
                "5t4ff",
                "0ffici4l",
                "N3w m3mb3r",
                "Admin1",
                "New member 3",
                SMALL_CAPS_PYNAPLI_ADMIN,
                SMALL_CAPS_STAFF,
                SMALL_CAPS_SUPPORT,
            )
        for (name in reserved) {
            assertTrue(name.isReservedDisplayName(), "expected reserved: $name -> ${displayNameSkeleton(name, foldDigits = true)}")
        }
        val allowed = listOf("Maya 23", "Sam & Alex 4ever", "Room 101", "Jo 7", "Team4Fun Tom", "Liam 1990", "Steam 5")
        for (name in allowed) {
            assertTrue(!name.isReservedDisplayName(), "expected allowed: $name -> ${displayNameSkeleton(name, foldDigits = true)}")
        }
    }

    // Built from code points so no invisible or look-alike character sits in the source.
    private companion object {
        val RLO = Char(0x202E)
        val LRM = Char(0x200E)
        val RLM = Char(0x200F)
        val ALM = Char(0x061C)
        val ZWNJ = Char(0x200C)
        val FAMILY_EMOJI = String(Character.toChars(0x1F469)) + Char(0x200D) + String(Character.toChars(0x1F467))

        // "ᴘʏɴᴀᴘʟɪ ᴀᴅᴍɪɴ", "ꜱᴛᴀꜰꜰ", "ꜱᴜᴘᴘᴏʀᴛ" in Latin small capitals.
        val SMALL_CAPS_PYNAPLI_ADMIN =
            String(intArrayOf(0x1D18, 0x028F, 0x0274, 0x1D00, 0x1D18, 0x029F, 0x026A, 0x20, 0x1D00, 0x1D05, 0x1D0D, 0x026A, 0x0274), 0, 13)
        val SMALL_CAPS_STAFF = String(intArrayOf(0xA731, 0x1D1B, 0x1D00, 0xA730, 0xA730), 0, 5)
        val SMALL_CAPS_SUPPORT = String(intArrayOf(0xA731, 0x1D1C, 0x1D18, 0x1D18, 0x1D0F, 0x0280, 0x1D1B), 0, 7)
        val RLI = Char(0x2067)
        val PDI = Char(0x2069)
        val NBSP = Char(0x00A0)
        val EM_SPACE = Char(0x2003)
        val ZWSP = Char(0x200B)
        val ZWJ = Char(0x200D)
        val CYRILLIC_E = Char(0x0435)
        val CYRILLIC_U = Char(0x0443)
        val GREEK_RHO = Char(0x03A1)
        val FULLWIDTH_NEW = String(charArrayOf(Char(0xFF2E), Char(0xFF45), Char(0xFF57)))
    }
}
