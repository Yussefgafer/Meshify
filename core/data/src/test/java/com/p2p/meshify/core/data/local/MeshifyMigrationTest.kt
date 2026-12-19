package com.p2p.meshify.core.data.local

import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Runs the real [MeshifyDatabase] migration chain against the exported schema
 * JSONs: the helper builds a database at an old version from that version's
 * schema, applies the migrations, then validates the result against the latest
 * schema's identity hash — a wrong DDL (missing column, wrong index, missing
 * table) fails here with "Migration didn't hand-match" instead of on a user's
 * device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MeshifyMigrationTest {
    @get:Rule
    val helper: MigrationTestHelper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            MeshifyDatabase::class.java,
        )

    @Test
    fun `v3 database migrates through 4 to 10 and validates`() {
        // v3 is the oldest exported schema (the pre-v2 schemas were never
        // exported). Starting here exercises 3_4, 4_5, 5_6, 6_7, 7_8, 8_9 and 9_10.
        helper.createDatabase("migrate-from-3.db", 3).close()
        helper.runMigrationsAndValidate(
            "migrate-from-3.db",
            10,
            true,
            *MeshifyDatabase.MIGRATIONS.drop(2).toTypedArray(),
        )
    }

    @Test
    fun `v5 database migrates through 6 to 10 and validates`() {
        helper.createDatabase("migrate-from-5.db", 5).close()
        helper.runMigrationsAndValidate(
            "migrate-from-5.db",
            10,
            true,
            *MeshifyDatabase.MIGRATIONS.drop(4).toTypedArray(),
        )
    }

    @Test
    fun `migration chain covers every version step without gaps`() {
        val migrations: Array<Migration> = MeshifyDatabase.MIGRATIONS
        assertEquals("chain must start at version 1", 1, migrations.first().startVersion)
        assertEquals("chain must end at version 10", 10, migrations.last().endVersion)
        for (i in 0 until migrations.size - 1) {
            assertEquals(
                "gap between migration ${migrations[i].startVersion}->${migrations[i].endVersion} " +
                    "and ${migrations[i + 1].startVersion}->${migrations[i + 1].endVersion}",
                migrations[i].endVersion,
                migrations[i + 1].startVersion,
            )
        }
        for (migration in migrations) {
            assertEquals(
                "migration ${migration.startVersion}->${migration.endVersion} must advance exactly one version",
                1,
                migration.endVersion - migration.startVersion,
            )
        }
    }
}
