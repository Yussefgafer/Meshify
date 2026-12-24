package com.p2p.meshify.core.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real [MeshifyDatabase] migration chain on device SQLite via
 * [MigrationTestHelper]. The helper builds a database at an old version from
 * that version's exported schema JSON, applies the migrations, then validates
 * the result against the latest schema's identity hash.
 *
 * Coverage: 3 -> 12 and 5 -> 12 on real Android SQLite. Schemas 1 and 2 were
 * never exported, so v1 and v2 installs are not directly exercised here;
 * starting at v3 means [MeshifyDatabase.MIGRATION_1_2] and
 * [MeshifyDatabase.MIGRATION_2_3] do not run in these tests. Those two
 * migrations only add indexes and a nullable column and are covered by the
 * JVM Robolectric chain test instead.
 */
@RunWith(AndroidJUnit4::class)
class MeshifyMigrationInstrumentedTest {
    @get:Rule
    val helper: MigrationTestHelper =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            MeshifyDatabase::class.java,
        )

    @Test
    fun v3DatabaseMigratesTo12OnDeviceSQLiteAndValidates() {
        helper.createDatabase("instrumented-migrate-from-3.db", 3).close()
        helper.runMigrationsAndValidate(
            "instrumented-migrate-from-3.db",
            12,
            true,
            *MeshifyDatabase.MIGRATIONS.filter { it.startVersion >= 3 }.toTypedArray(),
        )
    }

    @Test
    fun v5DatabaseMigratesTo12OnDeviceSQLiteAndValidates() {
        helper.createDatabase("instrumented-migrate-from-5.db", 5).close()
        helper.runMigrationsAndValidate(
            "instrumented-migrate-from-5.db",
            12,
            true,
            *MeshifyDatabase.MIGRATIONS.filter { it.startVersion >= 5 }.toTypedArray(),
        )
    }
}
