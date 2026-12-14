package com.pynapli.server.safety

import com.pynapli.server.grid.insertActiveProfileLink
import com.pynapli.server.grid.insertDiscoverableUser
import com.pynapli.server.profile.JdbcProfileRepository
import com.pynapli.server.profile.ProfileService
import com.pynapli.server.profilelink.JdbcProfileLinkRepository
import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.shared.network.dto.BlockSummaryDto
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MC-2 (M14): "Also block {partner}". Tom blocks Alex, who is linked with Jo. The flag blocks Jo too only when Alex's
 * profile would show Jo to Tom (ProfileService.visibleLinkedPartnerUserId, the rule that fills `linkedPartner`);
 * otherwise it is ignored with the same answer and the same Blocked list. Kim is single.
 */
class BlockLinkedPartnerIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource
    private val tom = UUID.fromString("00000000-0000-0000-0000-000000000c21")
    private val alex = UUID.fromString("00000000-0000-0000-0000-000000000c22")
    private val jo = UUID.fromString("00000000-0000-0000-0000-000000000c23")
    private val kim = UUID.fromString("00000000-0000-0000-0000-000000000c24")
    private val blocks = JdbcBlockRepository(dataSource)
    private val hides = JdbcHiddenProfileRepository(dataSource)
    private val links = JdbcProfileLinkRepository(dataSource)

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
        listOf(tom to "Tom", alex to "Alex", jo to "Jo", kim to "Kim")
            .forEachIndexed { index, (id, name) -> dataSource.insertDiscoverableUser(id, name, 30 + index, -79.38, 43.65) }
        dataSource.insertActiveProfileLink(userId = alex, linkedUserId = jo)
        dataSource.insertActiveProfileLink(userId = jo, linkedUserId = alex)
    }

    private fun service(): BlockService {
        val profiles =
            ProfileService(
                repository = JdbcProfileRepository(dataSource),
                blockRepository = blocks,
                hiddenProfileRepository = hides,
            )
        return BlockService(repository = blocks, visibleLinkedPartner = profiles::visibleLinkedPartnerUserId)
    }

    private suspend fun blockedByTom(): Set<UUID> =
        service()
            .listBlocks(tom)
            .blocks
            .map { UUID.fromString(it.blockedUserId) }
            .toSet()

    private fun BlockSummaryDto.shape() = copy(createdAt = "")

    @Test
    fun alsoBlockPartnerBlocksVisibleLinkedPartner() =
        runBlocking<Unit> {
            val summary = service().blockUser(tom, alex.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertEquals(alex.toString(), summary.blockedUserId)
            assertEquals(setOf(alex, jo), blockedByTom())
            assertTrue(blocks.isBlockedEitherWay(tom, jo))
            assertEquals(jo, links.getSummary(alex).current?.otherUserId, "the couple's own link is untouched")
        }

    @Test
    fun withoutTheFlagOnlyTheTargetIsBlocked() =
        runBlocking<Unit> {
            service().blockUser(tom, alex.toString(), reason = null)

            assertEquals(setOf(alex), blockedByTom())
            assertFalse(blocks.isBlockedEitherWay(tom, jo))
        }

    @Test
    fun hiddenLinkIgnoresFlag() =
        runBlocking<Unit> {
            val single = service().blockUser(tom, kim.toString(), reason = "Spam", alsoBlockLinkedPartner = true)
            service().unblockUser(tom, kim.toString())
            execute("UPDATE discovery_settings SET partner_visibility = 'hidden' WHERE user_id = ?", alex)

            val hidden = service().blockUser(tom, alex.toString(), reason = "Spam", alsoBlockLinkedPartner = true)

            assertEquals(single.shape().copy(blockedUserId = alex.toString()), hidden.shape(), "same answer as for a single")
            assertEquals(setOf(alex), blockedByTom())
            assertFalse(blocks.isBlockedEitherWay(tom, jo))
            assertEquals(jo, links.getSummary(alex).current?.otherUserId)
        }

    @Test
    fun aPartnerTheBlockerHidIsNotBlockedByTheFlag() =
        runBlocking<Unit> {
            hides.hideProfile(tom, jo)

            service().blockUser(tom, alex.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertEquals(setOf(alex), blockedByTom())
            assertFalse(blocks.isBlockedEitherWay(tom, jo))
        }

    @Test
    fun anIncognitoTargetsPartnerIsNotBlockedByTheFlag() =
        runBlocking<Unit> {
            execute("UPDATE discovery_settings SET incognito = true WHERE user_id = ?", alex)

            service().blockUser(tom, alex.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertEquals(setOf(alex), blockedByTom())
            assertFalse(blocks.isBlockedEitherWay(tom, jo))
        }

    @Test
    fun flagWithoutAPartnerIsANoOp() =
        runBlocking<Unit> {
            val summary = service().blockUser(tom, kim.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertEquals(kim.toString(), summary.blockedUserId)
            assertEquals(setOf(kim), blockedByTom())
        }

    @Test
    fun partnerAlreadyBlockedIsIdempotent() =
        runBlocking<Unit> {
            service().blockUser(tom, jo.toString(), reason = "First")

            val summary = service().blockUser(tom, alex.toString(), reason = null, alsoBlockLinkedPartner = true)
            service().blockUser(tom, alex.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertEquals(alex.toString(), summary.blockedUserId)
            assertEquals(setOf(alex, jo), blockedByTom())
            assertEquals(1, count("SELECT count(*) FROM user_blocks WHERE blocker_user_id = ? AND blocked_user_id = ?", tom, jo))
            assertEquals(1, count("SELECT count(*) FROM user_blocks WHERE blocker_user_id = ? AND blocked_user_id = ?", tom, alex))
            val reason =
                service()
                    .listBlocks(tom)
                    .blocks
                    .first { it.blockedUserId == jo.toString() }
                    .reason
            assertEquals("First", reason, "the earlier block keeps its reason")
        }

    @Test
    fun bothRowsAreIndependentlyUnblockable() =
        runBlocking<Unit> {
            service().blockUser(tom, alex.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertTrue(service().unblockUser(tom, jo.toString()))
            assertEquals(setOf(alex), blockedByTom())
            assertTrue(blocks.isBlockedEitherWay(tom, alex))

            assertTrue(service().unblockUser(tom, alex.toString()))
            assertEquals(emptySet(), blockedByTom())
        }

    @Test
    fun theSecondRowNeedsTheLinkStillActiveInTheTransaction() =
        runBlocking<Unit> {
            // Kim is not linked with Alex (as after an unlink that raced the visibility read): no second row.
            blocks.blockWithLinkedPartner(tom, alex, null, linkedPartnerUserId = kim)

            assertEquals(setOf(alex), blockedByTom())
            assertFalse(blocks.isBlockedEitherWay(tom, kim))
        }

    @Test
    fun blockingYourOwnPartnerWithTheFlagNeverBlocksYourself() =
        runBlocking<Unit> {
            val summary = service().blockUser(alex, jo.toString(), reason = null, alsoBlockLinkedPartner = true)

            assertEquals(jo.toString(), summary.blockedUserId)
            assertEquals(listOf(jo.toString()), service().listBlocks(alex).blocks.map { it.blockedUserId })
            assertEquals(0, count("SELECT count(*) FROM user_blocks WHERE blocker_user_id = blocked_user_id"))
            assertNull(links.getSummary(alex).current, "SEC-7: blocking your own partner still ends the link")
            assertNull(links.getSummary(jo).current)
        }

    @Test
    fun twoCouplesBlockingEachOtherWithTheFlagAtOnceBothSucceed() =
        runBlocking<Unit> {
            // Tom and Kim are a couple too. Before the id-ordered lock each transaction held its own couple's link
            // FOR UPDATE and then waited FOR SHARE on the other's: a deadlock (40P01) and a 500 for one of them.
            dataSource.insertActiveProfileLink(userId = tom, linkedUserId = kim)
            dataSource.insertActiveProfileLink(userId = kim, linkedUserId = tom)
            repeat(25) {
                execute("DELETE FROM user_blocks WHERE blocker_user_id IN (?, ?)", tom, alex)
                val start = CompletableDeferred<Unit>()
                val tomBlocks =
                    async(Dispatchers.IO) {
                        start.await()
                        blocks.blockWithLinkedPartner(tom, alex, null, linkedPartnerUserId = jo)
                    }
                val alexBlocks =
                    async(Dispatchers.IO) {
                        start.await()
                        blocks.blockWithLinkedPartner(alex, tom, null, linkedPartnerUserId = kim)
                    }
                start.complete(Unit)
                tomBlocks.await()
                alexBlocks.await()

                assertEquals(setOf(alex, jo), blockedByTom())
                assertEquals(
                    setOf(tom, kim),
                    service()
                        .listBlocks(alex)
                        .blocks
                        .map { UUID.fromString(it.blockedUserId) }
                        .toSet(),
                )
            }
            assertEquals(jo, links.getSummary(alex).current?.otherUserId, "neither couple's own link is touched")
            assertEquals(kim, links.getSummary(tom).current?.otherUserId)
        }

    private fun execute(
        sql: String,
        vararg args: Any,
    ) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeUpdate()
            }
        }
    }

    private fun count(
        sql: String,
        vararg args: Any,
    ): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { index, arg -> statement.setObject(index + 1, arg) }
                statement.executeQuery().use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }
}
