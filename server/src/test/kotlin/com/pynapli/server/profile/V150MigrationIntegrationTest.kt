package com.pynapli.server.profile

import com.pynapli.server.testsupport.PynapliTestDatabase
import com.pynapli.server.verification.insertVerificationUser
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * V150 (S2-4c: gender self-describe retired) re-run against seeded pre-migration rows: a self-described
 * gender goes back to "not picked yet" with its label cleared; the five keys, no gender, and an
 * orientation self-describe are untouched.
 */
class V150MigrationIntegrationTest {
    private val dataSource: DataSource = PynapliTestDatabase.dataSource

    @BeforeTest
    fun reset() {
        PynapliTestDatabase.reset()
    }

    @Test
    fun selfDescribedGenderIsClearedAndEverythingElseIsKept() {
        val selfDescribed = dataSource.insertVerificationUser("Self")
        val woman = dataSource.insertVerificationUser("Woman")
        val none = dataSource.insertVerificationUser("None")
        val orientationSelf = dataSource.insertVerificationUser("Orient")

        setIdentity(selfDescribed, gender = "self_describe", genderDetail = "Genderfluid")
        setIdentity(woman, gender = "woman", genderDetail = null)
        setIdentity(orientationSelf, gender = "man", genderDetail = null, orientation = "self_describe", orientationDetail = "Sapiosexual")

        runV150()

        assertNull(string("SELECT gender FROM profiles WHERE user_id = ?", selfDescribed))
        assertNull(string("SELECT gender_detail FROM profiles WHERE user_id = ?", selfDescribed))
        assertEquals("woman", string("SELECT gender FROM profiles WHERE user_id = ?", woman))
        assertNull(string("SELECT gender FROM profiles WHERE user_id = ?", none))
        assertEquals("man", string("SELECT gender FROM profiles WHERE user_id = ?", orientationSelf))
        assertEquals("self_describe", string("SELECT orientation FROM profiles WHERE user_id = ?", orientationSelf))
        assertEquals("Sapiosexual", string("SELECT orientation_detail FROM profiles WHERE user_id = ?", orientationSelf))
    }

    private fun runV150() {
        val sql =
            requireNotNull(javaClass.classLoader.getResource("db/migration/V150__retire_gender_self_describe.sql")) { "V150 not on the classpath" }
                .readText()
        dataSource.connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    private fun setIdentity(
        userId: UUID,
        gender: String?,
        genderDetail: String?,
        orientation: String? = null,
        orientationDetail: String? = null,
    ) {
        dataSource.connection.use { connection ->
            connection
                .prepareStatement(
                    "UPDATE profiles SET gender = ?, gender_detail = ?, orientation = ?, orientation_detail = ? WHERE user_id = ?",
                ).use { statement ->
                    statement.setString(1, gender)
                    statement.setString(2, genderDetail)
                    statement.setString(3, orientation)
                    statement.setString(4, orientationDetail)
                    statement.setObject(5, userId)
                    statement.executeUpdate()
                }
        }
    }

    private fun string(
        sql: String,
        userId: UUID,
    ): String? =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, userId)
                statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }
}
