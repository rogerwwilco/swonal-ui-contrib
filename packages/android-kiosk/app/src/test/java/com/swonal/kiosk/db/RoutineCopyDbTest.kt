package com.swonal.kiosk.db

import androidx.sqlite.execSQL
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Copying a routine to another lifter (or duplicating it): stored verbatim, unscheduled, marked for sync. */
class RoutineCopyDbTest {

    @TempDir
    lateinit var tempDir: Path

    private fun exec(db: SwonalDatabase, sql: String) = runBlocking { db.withTx { c -> c.execSQL(sql) } }

    /** A routine row as stored. */
    private data class Row(
        val userId: String,
        val name: String,
        val description: String?,
        val blocksJson: String,
        val scheduleJson: String?,
        val archivedAtMs: Long?,
        val dirtySync: Int,
        val updatedAtMs: Long
    )

    private fun stored(db: SwonalDatabase, id: String): Row = runBlocking {
        db.withDb { c ->
            c.prepare(
                "SELECT user_id, name, description, blocks_json, schedule_days_json, archived_at_ms, dirty_sync, updated_at_ms " +
                    "FROM workout_templates WHERE id = ?"
            ).useStmt { s ->
                s.bindText(1, id)
                check(s.step())
                Row(
                    s.getText(0), s.getText(1), db.getNullableText(s, 2), s.getText(3), db.getNullableText(s, 4),
                    db.getNullableLong(s, 5), s.getInt(6), s.getLong(7)
                )
            }
        }
    }

    private fun rowCount(db: SwonalDatabase): Long = runBlocking {
        db.withDb { c -> db.queryLongUnlocked(c, "SELECT COUNT(*) FROM workout_templates") }
    }

    private class Fixture(
        val db: SwonalDatabase,
        val owner: User,
        val other: User,
        val press: Exercise,
        val source: WorkoutTemplate
    )

    /**
     * Two blocks with a fixed weight, a non-standard mode with a modifier and an accessory, and an
     * AUTO step. The stored JSON is then rewritten by hand (spacing, an unknown key) so a re-encoded
     * copy would differ from a verbatim one.
     */
    private fun fixture(): Fixture = runBlocking {
        val db = SwonalDatabase(tempDir.resolve("copy.db").toFile().absolutePath)
        val owner = db.createUser("Ana")
        val other = db.createUser("Ben")
        val press = db.createExercise(name = "Press", muscleGroup = "Chest")
        val row = db.createExercise(name = "Row", muscleGroup = "Back")
        val blocks = listOf(
            WorkoutBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = 90,
                items = listOf(
                    WorkoutBlockItem(press.id, sets = 4, targetReps = 8, targetWeightLb = 47.5),
                    WorkoutBlockItem(
                        row.id, sets = 3, targetReps = 12, mode = "eccentric", modifierPct = 15,
                        targetWeightLb = 62.5, accessory = "ROPE"
                    )
                )
            ),
            WorkoutBlock(
                blockType = "SUPERSET",
                restSeconds = 45,
                items = listOf(WorkoutBlockItem(press.id, targetWeightLb = 30.0, autoWeight = true))
            )
        )
        val created = db.createTemplate(
            owner.id, "Push Day", "Heavy upper", blocks, scheduleDays = listOf(1, 4), requireKnownExercises = true
        )
        val handJson = """[ {"blockType":"STRAIGHT_SET", "restSeconds":90, "futureKey":1, "items":[""" +
            """{"exerciseId":"${press.id}","sets":4,"targetReps":8,"targetWeightLb":47.5}, """ +
            """{"exerciseId":"${row.id}","sets":3,"targetReps":12,"mode":"eccentric","modifierPct":15,""" +
            """"targetWeightLb":62.5,"accessory":"ROPE"}]}, """ +
            """{"blockType":"SUPERSET","restSeconds":45,"items":[{"exerciseId":"${press.id}","targetWeightLb":30.0,"autoWeight":true}]} ]"""
        exec(db, "UPDATE workout_templates SET blocks_json = '$handJson' WHERE id = '${created.id}'")
        val source = db.getTemplateById(created.id)!!
        check(source.blocks == blocks) { "the hand-written JSON must decode to the same steps" }
        Fixture(db, owner, other, press, source)
    }

    @Test
    fun `a copy to another lifter is a new routine with the same steps byte for byte, unscheduled and marked for sync`() =
        runBlocking {
            val f = fixture()
            try {
                exec(f.db, "UPDATE workout_templates SET dirty_sync = 0, updated_at_ms = 5")
                val sourceBefore = stored(f.db, f.source.id)

                val copy = f.db.copyTemplate(f.source.id, f.other.id)!!

                assertNotEquals(f.source.id, copy.id)
                assertEquals(f.other.id, copy.userId)
                assertEquals("Push Day", copy.name)
                assertEquals("Heavy upper", copy.description)
                assertEquals(f.source.blocksJson, copy.blocksJson)
                assertEquals(f.source.blocks, copy.blocks)
                assertEquals(emptyList<Int>(), copy.scheduleDays)
                assertNull(copy.archivedAt)
                assertNull(copy.lastCompletedAt)

                val row = stored(f.db, copy.id)
                assertEquals(f.other.id, row.userId)
                assertEquals("Push Day", row.name)
                assertEquals("Heavy upper", row.description)
                assertEquals(sourceBefore.blocksJson, row.blocksJson)
                assertEquals("[]", row.scheduleJson)
                assertNull(row.archivedAtMs)
                assertEquals(1, row.dirtySync)
                assertTrue(row.updatedAtMs > 5, "updated_at_ms = ${row.updatedAtMs}")

                // The source is untouched (not even marked for sync).
                assertEquals(sourceBefore, stored(f.db, f.source.id))
                // The other lifter's list reads it back the same.
                val listed = f.db.listTemplates(f.other.id).single()
                assertEquals(copy.copy(lastCompletedAt = null), listed)
            } finally {
                f.db.close()
            }
        }

    @Test
    fun `a kg lifter's copy keeps the stored lb weights, unlike createTemplate's unit normalization`() = runBlocking {
        val f = fixture()
        try {
            val kgLifter = f.db.createUser("Kai", weightUnit = "KG")
            // Through the engine, as the Workout Library copies.
            val copy = LocalWorkoutEngine(f.db).copyTemplate(f.source.id, kgLifter.id)!!

            assertEquals(f.source.blocksJson, stored(f.db, copy.id).blocksJson)
            val weights = copy.blocks.flatMap { b -> b.items.map { it.targetWeightLb } }
            assertEquals(listOf(47.5, 62.5, 30.0), weights)
            assertEquals(
                weights,
                f.db.getTemplateById(copy.id)!!.blocks.flatMap { b -> b.items.map { it.targetWeightLb } }
            )
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a duplicate for the routine's own lifter gets the copy suffix and both stay listed`() = runBlocking {
        val f = fixture()
        try {
            val dup = f.db.copyTemplate(f.source.id, f.owner.id)!!

            assertEquals(f.owner.id, dup.userId)
            assertEquals("Push Day (copy)", dup.name)
            assertEquals("Push Day (copy)", stored(f.db, dup.id).name)
            assertEquals(f.source.blocksJson, dup.blocksJson)
            assertEquals(
                setOf(f.source.id to "Push Day", dup.id to "Push Day (copy)"),
                f.db.listTemplates(f.owner.id).map { it.id to it.name }.toSet()
            )
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a name past the sync limit is shortened in the stored copy and the push, the source keeps it`() = runBlocking {
        val f = fixture()
        try {
            val longName = buildString { for (i in 0 until 13) append("Long name ") }
            check(longName.length == 130)
            f.db.updateTemplate(f.source.id, name = longName)
            exec(f.db, "UPDATE workout_templates SET dirty_sync = 0")

            val copy = f.db.copyTemplate(f.source.id, f.other.id)!!
            val dup = f.db.copyTemplate(f.source.id, f.owner.id)!!

            assertEquals(longName.take(120), copy.name)
            assertEquals(longName.take(120), stored(f.db, copy.id).name)
            assertEquals(longName.take(113) + " (copy)", stored(f.db, dup.id).name)
            assertEquals(longName, stored(f.db, f.source.id).name)
            val pushed = f.db.collectSyncPushRequest().templates
            assertEquals(setOf(copy.id, dup.id), pushed.map { it.id }.toSet())
            assertTrue(pushed.all { it.name.length <= 120 }, pushed.map { it.name.length }.toString())
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `an archived, scheduled and completed routine copies as not archived, unscheduled and never done`() = runBlocking {
        val f = fixture()
        try {
            exec(
                f.db,
                "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms) " +
                    "VALUES ('s1', '${f.owner.id}', '${f.source.id}', '2026-12-04T09:00:00.000Z', '2026-12-04T10:00:00.000Z', 1)"
            )
            f.db.setTemplateArchived(f.source.id, true)
            val archived = f.db.getTemplateById(f.source.id)!!
            check(archived.archivedAt != null && archived.scheduleDays == listOf(1, 4) && archived.lastCompletedAt != null)

            val copy = f.db.copyTemplate(f.source.id, f.other.id)!!

            assertNull(copy.archivedAt)
            assertEquals(emptyList<Int>(), copy.scheduleDays)
            assertNull(copy.lastCompletedAt)
            val readBack = f.db.getTemplateById(copy.id)!!
            assertNull(readBack.archivedAt)
            assertEquals(emptyList<Int>(), readBack.scheduleDays)
            assertNull(readBack.lastCompletedAt)
            assertNull(stored(f.db, copy.id).archivedAtMs)
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a missing or deleted routine or lifter copies nothing`() = runBlocking {
        val f = fixture()
        try {
            val before = rowCount(f.db)
            assertNull(f.db.copyTemplate("no-such-routine", f.other.id))
            assertNull(f.db.copyTemplate(f.source.id, "no-such-lifter"))
            assertTrue(f.db.deleteUser(f.other.id))
            assertNull(f.db.copyTemplate(f.source.id, f.other.id))
            assertEquals(before, rowCount(f.db))

            f.db.deleteTemplate(f.source.id)
            assertNull(f.db.copyTemplate(f.source.id, f.owner.id))
            assertEquals(before, rowCount(f.db))
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a step with a deleted exercise, or no readable steps, is refused and nothing is inserted`() = runBlocking {
        val f = fixture()
        try {
            val before = rowCount(f.db)
            exec(f.db, "UPDATE exercises SET deleted_at_ms = 1 WHERE id = '${f.press.id}'")
            val unknown = assertThrows(UnknownExerciseException::class.java) {
                runBlocking { f.db.copyTemplate(f.source.id, f.other.id) }
            }
            assertEquals(listOf(f.press.id), unknown.exerciseIds)
            assertEquals(before, rowCount(f.db))

            for (blocksJson in listOf("not json", "[]", """[{"blockType":"STRAIGHT_SET","items":[]}]""")) {
                exec(f.db, "UPDATE workout_templates SET blocks_json = '$blocksJson' WHERE id = '${f.source.id}'")
                val empty = assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { f.db.copyTemplate(f.source.id, f.other.id) }
                }
                assertEquals("Routine has no steps to copy", empty.message)
                assertEquals(before, rowCount(f.db))
            }
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `the copy is pushed like any new routine, under its new lifter with the steps as stored`() = runBlocking {
        val f = fixture()
        try {
            exec(f.db, "UPDATE workout_templates SET dirty_sync = 0")
            val copy = f.db.copyTemplate(f.source.id, f.other.id)!!

            val pushed = f.db.collectSyncPushRequest().templates.single()
            assertEquals(copy.id, pushed.id)
            assertEquals(f.other.id, pushed.userId)
            assertEquals("Push Day", pushed.name)
            assertEquals("Heavy upper", pushed.description)
            assertEquals(f.source.blocksJson, pushed.blocksJson)
            assertEquals(emptyList<Int>(), pushed.scheduleDays)
            assertNull(pushed.deletedAtMs)
            assertNull(pushed.archivedAtMs)
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `createTemplate still stores what it did before its insert was shared with the copy`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Ana")
            val ex = db.createExercise(name = "Press", muscleGroup = "Chest")
            val blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(ex.id, targetWeightLb = 40.0))))

            val tpl = db.createTemplate(user.id, "Created", null, blocks, scheduleDays = listOf(3, 1, 3, 9))

            assertEquals(listOf(1, 3), tpl.scheduleDays)
            assertEquals(SwonalJson.encodeToString(blocks), tpl.blocksJson)
            assertEquals(blocks, tpl.blocks)
            val row = stored(db, tpl.id)
            assertEquals(user.id, row.userId)
            assertEquals("Created", row.name)
            assertNull(row.description)
            assertEquals(tpl.blocksJson, row.blocksJson)
            assertEquals("[1,3]", row.scheduleJson)
            assertNull(row.archivedAtMs)
            assertEquals(1, row.dirtySync)
            assertEquals(IsoTime.parseUtcMs(tpl.updatedAt), row.updatedAtMs)
            assertEquals(tpl.copy(lastCompletedAt = null), db.getTemplateById(tpl.id))
        } finally {
            db.close()
        }
    }
}
