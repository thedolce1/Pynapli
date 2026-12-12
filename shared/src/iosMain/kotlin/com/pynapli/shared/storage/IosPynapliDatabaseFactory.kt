package com.pynapli.shared.storage

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileProtectionKey
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask

/**
 * The app's SQLite store, kept out of backups and encrypted at rest (SEC-7, #1).
 *
 * The store caches Grid cards (names, photos, partner minis), the offline swipe queue and onboarding
 * progress: who someone saw nearby on a swinger app. iOS puts Application Support in iCloud and
 * Finder backups by default, so the database lives in its own directory that is:
 *  - excluded from backup (`NSURLIsExcludedFromBackupKey` on the directory covers every file in it,
 *    including SQLite's `-wal` / `-shm` / `-journal` siblings), the iOS twin of Android's
 *    `allowBackup="false"`;
 *  - `NSFileProtectionCompleteUntilFirstUserAuthentication`: unreadable on a device not unlocked
 *    since boot. Files SQLite creates later inherit the directory's class; existing files are set
 *    again on every open in case an earlier build made them without it.
 *
 * A failure to set either is not fatal (the app still opens), but it never falls back to the old
 * default directory. Verify on a device with `docs/IOS_BRINGUP_PLAN.md` step 2's backup check.
 *
 * STATUS: type-checked by `compileKotlinIosSimulatorArm64` only, like the rest of iosMain.
 */
class IosPynapliDatabaseFactory {
    fun createDatabase(): PynapliDatabase {
        val directory = protectedDatabaseDirectory()
        val driver =
            NativeSqliteDriver(
                schema = PynapliDatabase.Schema,
                name = DATABASE_NAME,
                onConfiguration = { config ->
                    config.copy(extendedConfig = config.extendedConfig.copy(basePath = directory))
                },
            )
        protectExistingFiles(directory)
        return PynapliDatabase(driver)
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun protectedDatabaseDirectory(): String {
        val fileManager = NSFileManager.defaultManager
        val support =
            // Positional on purpose: Objective-C selectors, so argument names are not Kotlin's to choose.
            fileManager.URLForDirectory(NSApplicationSupportDirectory, NSUserDomainMask, null, true, null)
                ?: error("Application Support is unavailable")
        val directory =
            support.URLByAppendingPathComponent(DIRECTORY_NAME, true)
                ?: error("Database directory URL could not be built")
        val protection = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication)
        fileManager.createDirectoryAtURL(directory, true, protection, null)
        excludeFromBackup(directory)
        return directory.path ?: error("Database directory has no path")
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun excludeFromBackup(url: NSURL) {
        url.setResourceValue(true, NSURLIsExcludedFromBackupKey, null)
    }

    @OptIn(ExperimentalForeignApi::class)
    private fun protectExistingFiles(directory: String) {
        val fileManager = NSFileManager.defaultManager
        val protection = mapOf<Any?, Any?>(NSFileProtectionKey to NSFileProtectionCompleteUntilFirstUserAuthentication)
        fileManager.setAttributes(protection, directory, null)
        for (suffix in DATABASE_FILE_SUFFIXES) {
            val path = "$directory/$DATABASE_NAME$suffix"
            if (!fileManager.fileExistsAtPath(path)) continue
            fileManager.setAttributes(protection, path, null)
            excludeFromBackup(NSURL.fileURLWithPath(path))
        }
    }

    private companion object {
        const val DATABASE_NAME = "pynapli.db"
        const val DIRECTORY_NAME = "pynapli-private"
        val DATABASE_FILE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")
    }
}
