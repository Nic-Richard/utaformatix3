package io

import core.exception.IllegalFileException
import core.external.JsZip
import core.model.ExportNotification
import core.model.ExportResult
import core.model.FeatureConfig
import core.model.Format
import core.model.ImportParams
import core.model.Pitch
import core.model.Tempo
import core.model.TimeSignature
import helpers.readText
import helpers.toFile
import helpers.zippedFile
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.w3c.files.Blob
import org.w3c.files.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(DelicateCoroutinesApi::class)
class VprxTest {
    private val params = ImportParams()
    private val pitchFeatures = listOf(FeatureConfig.ConvertPitch)

    @Test
    fun testParseNotesAndDirectPitch() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "sample.vprx",
                    "Project/sequence.json",
                    """
                    {
                      "title": "Test project",
                      "masterTrack": {
                        "tempo": {"global": {"isEnabled": false, "value": 12000}, "events": [{"pos": 0, "value": 17400}]},
                        "timeSig": {"events": [{"bar": 0, "numer": 3, "denom": 4}]}
                      },
                      "tracks": [
                        {"type": 1, "name": "Audio", "parts": [{"pos": 0, "duration": null, "wav": {"name": "test.wav"}}]},
                        {"type": 2, "name": "Voice", "parts": [{"pos": 480, "notes": [{
                          "pos": 120, "duration": 240, "number": 60, "lyric": "la", "phoneme": "l a",
                          "directPitches": [{"pos": -1, "value": 10.0}, {"pos": 12, "value": 25.5},
                                            {"pos": 36, "value": "ZeroPitch"}]
                        }]}]}
                      ]
                    }
                    """.trimIndent(),
                )
            val format = Format.importable.first { it.match(listOf(file)) }
            val project = format.parser(listOf(file), params)
            val track = project.tracks.single()
            val note = track.notes.single()

            assertEquals(Format.Vprx, project.format)
            assertEquals("Test project", project.name)
            assertEquals(174.0, project.tempos.single().bpm)
            assertEquals(3, project.timeSignatures.single().numerator)
            assertEquals("Voice", track.name)
            assertEquals(0, track.id)
            assertEquals(600L, note.tickOn)
            assertEquals(840L, note.tickOff)
            assertEquals(60, note.key)
            assertEquals("la", note.lyric)
            assertEquals("l a", note.phoneme)
            assertEquals(listOf(599L to 60.1, 612L to 60.255, 636L to null), track.pitch?.data)
            assertTrue(track.pitch?.isAbsolute == true)

            val simple = format.parser(listOf(file), ImportParams(simpleImport = true))
            assertEquals(track.notes, simple.tracks.single().notes)
            assertNull(simple.tracks.single().pitch)
        }

    @Test
    fun testParseMergesPitchTransitionStoredOnBothNotes() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "transitions.vprx",
                    "Project/sequence.json",
                    """
                    {"tracks":[
                      {"type":2,"parts":[{"pos":0,"notes":[
                        {"pos":0,"duration":120,"number":65,"directPitches":[
                          {"pos":110,"value":699.5},{"pos":128,"value":625}
                        ]},
                        {"pos":120,"duration":120,"number":72,"directPitches":[
                          {"pos":-10,"value":-0.5},{"pos":8,"value":4},{"pos":25,"value":"ZeroPitch"}
                        ]}
                      ]}]}
                    ]}
                    """.trimIndent(),
                )
            val project = Format.Vprx.parser(listOf(file), params)
            val pitch = checkNotNull(project.tracks.single().pitch)
            assertEquals(listOf(110L, 119L, 120L, 128L, 145L), pitch.data.map { it.first })
            listOf(71.995, 72.0175, 72.02, 72.04).zip(pitch.data).forEach { (value, point) ->
                assertEquals(value, checkNotNull(point.second), absoluteTolerance = 0.00001)
            }
            assertNull(pitch.data.last().second)

            val result = Format.Svp.generator(project, pitchFeatures)
            val json = result.blob.readText()
            val track = JSON.parse<dynamic>(json).tracks[0]
            val data = track.mainGroup.parameters.pitchDelta.points as Array<Double>
            val offsets =
                data
                    .asList()
                    .chunked(2)
                    .associate { (tick, cents) -> (tick / 1470000).toLong() to cents }
            assertEquals(72.0175, 65 + offsets.getValue(119L) / 100, absoluteTolerance = 0.00001)
            assertEquals(72.02, 72 + offsets.getValue(120L) / 100, absoluteTolerance = 0.00001)
        }

    @Test
    fun testParseGlobalTempoAndPitchBend() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "standard.vprx",
                    "Project/sequence.json",
                    """
                    {
                      "masterTrack":{"tempo":{"global":{"isEnabled":true,"value":13750},"events":[{"pos":0,"value":9000}]}},
                      "tracks":[{"type":0,"parts":[{"pos":240,"notes":[{"pos":0,"duration":120,"number":60}],"controllers":[
                        {"name":"pitchBend","events":[{"pos":24,"value":8191},{"pos":48,"value":8191}]},
                        {"name":"pitchBendSens","events":[{"pos":48,"value":12}]}
                      ]}]}]
                    }
                    """.trimIndent(),
                )
            val project = Format.Vprx.parser(listOf(file), params)

            assertEquals(137.5, project.tempos.single().bpm)
            assertEquals(0L, project.tempos.single().tickPosition)
            val pitch = checkNotNull(project.tracks.single().pitch)
            assertFalse(pitch.isAbsolute)
            assertEquals(listOf(264L to 2.0, 288L to 12.0), pitch.data)
        }

    @Test
    fun testParseRejectsZipWithoutSequence() =
        GlobalScope.promise {
            val file = zippedFile("broken.vprx", "Project/other.json", "{}")
            assertFailsWith<IllegalFileException.IllegalVprxFile> {
                Format.Vprx.parser(listOf(file), params)
            }
        }

    @Test
    fun testGenerateKeepsNotesTempoTimeSignatureAndPitch() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val source =
                original.copy(
                    tempos = listOf(Tempo(0, 174.25), Tempo(240, 120.0)),
                    timeSignatures = listOf(TimeSignature(0, 4, 4), TimeSignature(1, 3, 4)),
                )
            val readBack = Format.Vprx.parser(listOf(Format.Vprx.generator(source, pitchFeatures).toFile()), params)
            assertEquals(source.tempos, readBack.tempos)
            assertEquals(source.timeSignatures, readBack.timeSignatures)
            assertEquals(source.tracks, readBack.tracks)

            val notesOnly = Format.Vprx.generator(source, emptyList())
            val notesOnlyTrack =
                Format.Vprx
                    .parser(listOf(notesOnly.toFile()), params)
                    .tracks
                    .single()
            assertEquals(source.tracks.single().notes, notesOnlyTrack.notes)
            assertNull(notesOnlyTrack.pitch)
        }

    @Test
    fun testGenerateRelativePitch() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val track = original.tracks.single()
            val source =
                original.copy(
                    format = Format.UfData,
                    tracks = listOf(track.copy(pitch = Pitch(listOf(0L to 1.0, 300L to 0.0, 400L to null), false))),
                )
            val readBack = Format.Vprx.parser(listOf(Format.Vprx.generator(source, pitchFeatures).toFile()), params)
            val pitch = checkNotNull(readBack.tracks.single().pitch).data.toMap()
            assertEquals(61.0, pitch[239L])
            assertEquals(63.0, pitch[240L])
            assertEquals(63.0, pitch[299L])
            assertEquals(62.0, pitch[300L])
            assertEquals(62.0, pitch[399L])
            assertTrue(400L in pitch)
            assertNull(pitch[400L])
        }

    @Test
    fun testGenerateKeepsOriginalTrackSettings() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "parts.vprx",
                    "Project/sequence.json",
                    """
                    {"voices":[{"compID":"ORIGINALVOICE","name":"original"}],
                     "tracks":[{"type":2,"name":"Voice","styleName":"Soft","voice":{"compID":"ORIGINALVOICE"},"parts":[
                      {"pos":240,"controllers":[{"name":"breathiness","events":[]}],"notes":[
                        {"pos":0,"duration":120,"number":60,"lyric":"a","isMuted":true,"exp":{"accent":80},
                         "directPitches":[
                          {"pos":0,"value":50},{"pos":120,"value":"ZeroPitch"}
                        ]}
                      ]},
                      {"pos":720,"duration":480,"notes":[{"pos":0,"duration":120,"number":62,"lyric":"i"}]}
                    ]}]}
                    """.trimIndent(),
                )
            val original = Format.Vprx.parser(listOf(file), params)
            val track = original.tracks.single()
            val source = original.copy(tracks = listOf(track.copy(notes = track.notes.map { it.copy(lyric = "u") })))
            val output = Format.Vprx.generator(source, pitchFeatures)
            val zip = JsZip().loadAsync(output.blob).await()
            val sequence = checkNotNull(zip.file("Project/sequence.json")).async("string").await() as String
            val root = Json.parseToJsonElement(sequence).jsonObject
            val voice =
                root
                    .getValue("voices")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("ORIGINALVOICE", voice.getValue("compID").jsonPrimitive.content)
            val exportedTrack =
                root
                    .getValue("tracks")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("Soft", exportedTrack.getValue("styleName").jsonPrimitive.content)
            val parts = exportedTrack.getValue("parts").jsonArray.map { it.jsonObject }
            assertEquals(listOf(240L, 720L), parts.map { it.getValue("pos").jsonPrimitive.long })
            assertEquals(listOf(120L, 480L), parts.map { it.getValue("duration").jsonPrimitive.long })
            assertEquals(
                1,
                parts
                    .first()
                    .getValue("controllers")
                    .jsonArray.size,
            )
            val note =
                parts
                    .first()
                    .getValue("notes")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("u", note.getValue("lyric").jsonPrimitive.content)
            assertEquals(true, note.getValue("isMuted").jsonPrimitive.boolean)
            assertEquals(
                80,
                note
                    .getValue("exp")
                    .jsonObject
                    .getValue("accent")
                    .jsonPrimitive.int,
            )
            val reset =
                note
                    .getValue("directPitches")
                    .jsonArray
                    .last()
                    .jsonObject
            assertEquals(120L, reset.getValue("pos").jsonPrimitive.long)
            assertEquals("ZeroPitch", reset.getValue("value").jsonPrimitive.content)
        }

    @Test
    fun testGenerateGivesEveryNoteAPhoneme() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val track = original.tracks.single()
            val notes = listOf(track.notes[0].copy(phoneme = null), track.notes[1].copy(phoneme = "i"))
            val source = original.copy(format = Format.UfData, tracks = listOf(track.copy(notes = notes)))
            val output = Format.Vprx.generator(source, emptyList())
            val zip = JsZip().loadAsync(output.blob).await()
            val sequence = checkNotNull(zip.file("Project/sequence.json")).async("string").await() as String
            val exportedNotes =
                Json
                    .parseToJsonElement(sequence)
                    .jsonObject
                    .getValue("tracks")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("parts")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("notes")
                    .jsonArray
                    .map { it.jsonObject }
            assertEquals(listOf("a", "i"), exportedNotes.map { it.getValue("phoneme").jsonPrimitive.content })
            assertEquals(listOf(false, true), exportedNotes.map { it.getValue("isProtected").jsonPrimitive.boolean })
            assertFalse(ExportNotification.PhonemeResetRequiredV7 in output.notifications)

            val noPhonemes = source.copy(tracks = listOf(track.copy(notes = notes.map { it.copy(phoneme = null) })))
            val notifications = Format.Vprx.generator(noPhonemes, emptyList()).notifications
            assertTrue(ExportNotification.PhonemeResetRequiredV7 in notifications)
        }

    @Test
    fun testGenerateWhenOriginalFileCannotBeRead() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val source = original.copy(inputFiles = listOf(zippedFile("unavailable.vprx", "unrelated.json", "{}")))
            val readBack = Format.Vprx.parser(listOf(Format.Vprx.generator(source, pitchFeatures).toFile()), params)
            assertEquals(source.tracks, readBack.tracks)
        }

    @Test
    fun testConvertToEveryExportFormat() =
        GlobalScope.promise {
            val source = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val expected = source.tracks.flatMap { it.notes }.map { Triple(it.tickOn, it.tickOff, it.key) }
            for (format in Format.exportable) {
                val file = format.generator(source, pitchFeatures).toFile()
                assertTrue(file.name.endsWith(".${format.extension}"), format.displayName)
                val readBack = format.parser(listOf(file), params)
                val notes = readBack.tracks.flatMap { it.notes }.map { Triple(it.tickOn, it.tickOff, it.key) }
                assertEquals(expected, notes, "Notes in ${format.displayName} output")
            }
        }

    private suspend fun ExportResult.toFile(): File {
        if (!fileName.endsWith(".zip")) return blob.toFile(fileName)
        val zip = JsZip().loadAsync(blob).await()
        val entry = js("Object").keys(zip.asDynamic().files).unsafeCast<Array<String>>().single()
        val contents = checkNotNull(zip.file(entry)).async("blob").await() as Blob
        return contents.toFile(entry)
    }

    private suspend fun twoNoteFile() =
        zippedFile(
            "two-notes.vprx",
            "Project/sequence.json",
            """
            {"tracks":[{"type":2,"name":"Voice","parts":[{"pos":0,"notes":[
              {"pos":0,"duration":240,"number":60,"lyric":"a","phoneme":"a","directPitches":[
                {"pos":0,"value":0},{"pos":120,"value":35},{"pos":200,"value":"ZeroPitch"}
              ]},
              {"pos":240,"duration":240,"number":62,"lyric":"i","phoneme":"i","directPitches":[
                {"pos":0,"value":0},{"pos":100,"value":-25},{"pos":200,"value":"ZeroPitch"}
              ]}
            ]}]}]}
            """.trimIndent(),
        )
}
