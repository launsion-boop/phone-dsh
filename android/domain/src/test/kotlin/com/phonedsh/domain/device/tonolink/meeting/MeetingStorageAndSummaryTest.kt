// SPDX-License-Identifier: MIT
// phone-dsh — :domain tests: Meetings/<YYYYMMDD-HHMMSS>_rec<rec_id> storage,
// session.json/transcript.json/summary.md round-trips, retryable transcribing_failed state,
// silence-aware Ogg Opus chunking, and 5-section structured summary generation.

package com.phonedsh.domain.device.tonolink.meeting

import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingStorageAndSummaryTest {
    @Test
    fun repositoryPersistsSpecFolderLayoutAndRetryableTranscribingFailedFlow() {
        val tempRoot = Files.createTempDirectory("pdsh-meeting-repo-test").toFile()
        try {
            val repo = MeetingRepository(tempRoot, ZoneOffset.UTC)
            val started = Instant.parse("2026-12-07T08:00:00Z")
            val created = repo.createMeetingFolder(recId = 3L, deviceId = "PhoneAgent-7318", startedAtInstant = started)

            assertEquals("20261207-080000_rec3", created.folderName)
            assertTrue(repo.sessionFile(created.folderName).isFile)

            // Write a valid audio.opus file.
            val opusBytes = OggOpusMuxer.mux(listOf(byteArrayOf(0x18, 0x01), byteArrayOf(0x18, 0x02)))
            repo.audioFile(created.folderName).writeBytes(opusBytes)

            // Transition to transcribing_failed with marks preserved and audio intact.
            val failed = created.copy(
                endedAt = "2026-12-07T08:45:12Z",
                durationMs = 2_712_000L,
                totalFrames = 45_200L,
                droppedFrames = 0L,
                marks = listOf(
                    MeetingMark(seq = 1500L, tsMs = 90_000L, wallTime = "2026-12-07T08:01:30Z", note = "预算确认"),
                ),
                state = MeetingSessionState.TRANSCRIBING_FAILED,
                errorMessage = "ASR timeout",
            )
            repo.saveSession(failed)

            val reloadedFailed = requireNotNull(repo.loadSession(created.folderName))
            assertEquals(MeetingSessionState.TRANSCRIBING_FAILED, reloadedFailed.state)
            assertEquals("ASR timeout", reloadedFailed.errorMessage)
            assertEquals(1, reloadedFailed.marks.size)
            assertEquals(90_000L, reloadedFailed.marks[0].tsMs)
            assertTrue("audio.opus must be retained for retry", repo.audioFile(created.folderName).length() == opusBytes.size.toLong())

            // Retry succeeds: save transcript.json + summary.md and mark summarized.
            val transcript = MeetingTranscript(
                language = "zh",
                segments = listOf(
                    MeetingTranscriptSegment(1_200L, 6_800L, "Speaker 1", "我们先对齐下季度发布计划。"),
                    MeetingTranscriptSegment(88_000L, 95_000L, "Speaker 2", "预算下周三前由负责人跟进确认，目前存在供应链延期风险？"),
                ),
            )
            repo.saveTranscript(created.folderName, transcript)
            val summaryMd = MeetingSummaryBuilder.buildStructuredMarkdown(reloadedFailed, transcript)
            repo.saveSummary(created.folderName, summaryMd)
            repo.saveSession(reloadedFailed.copy(state = MeetingSessionState.SUMMARIZED, errorMessage = null))

            val reloadedTranscript = requireNotNull(repo.loadTranscript(created.folderName))
            assertEquals("zh", reloadedTranscript.language)
            assertEquals(2, reloadedTranscript.segments.size)
            assertEquals("Speaker 2", reloadedTranscript.segments[1].speaker)

            val reloadedSummary = requireNotNull(repo.loadSummary(created.folderName))
            for (heading in MeetingSummaryBuilder.REQUIRED_SECTION_HEADINGS) {
                assertTrue("summary missing heading $heading", reloadedSummary.contains(heading))
            }
            assertTrue("summary should highlight user mark timestamp [01:30]", reloadedSummary.contains("[01:30]"))
            assertTrue("summary should mark missing owner/deadline as 待明确", reloadedSummary.contains("待明确"))

            val timestamps = MeetingSummaryBuilder.extractTimestampsMs(reloadedSummary)
            assertTrue(timestamps.any { it.first == "[01:30]" && it.second == 90_000L })
            assertTrue(timestamps.any { it.first == "[01:28]" && it.second == 88_000L })

            val listed = repo.listSessions()
            assertEquals(1, listed.size)
            assertEquals(MeetingSessionState.SUMMARIZED, listed[0].state)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun audioChunkerSplitsLongRecordingsAtSilenceBoundariesIntoValidOpusSlices() {
        // 100 frames x 60 ms = 6,000 ms total. Place a clear silence run at frames 45..52.
        val packets = (0 until 100).map { i ->
            if (i in 45..52) OpusPacketUtil.silence(60) else byteArrayOf(0x18, 1, 2, 3, 4, 5, 6, 7)
        }
        val speechFlags = (0 until 100).map { i -> i !in 45..52 }
        val fullOpus = OggOpusMuxer.mux(packets)

        // Force chunking at maxChunkDurationMs = 3_600 ms (~60 frames).
        val slices = MeetingAudioChunker.chunkIfNeeded(
            opusFileBytes = fullOpus,
            speechFlags = speechFlags,
            maxChunkBytes = 10L * 1024L * 1024L,
            maxChunkDurationMs = 3_600L,
        )

        assertEquals(2, slices.size)
        assertEquals(0L, slices[0].startOffsetMs)
        assertEquals(slices[0].durationMs, slices[1].startOffsetMs)

        val part0 = OggOpusDemuxer.parse(slices[0].bytes)
        val part1 = OggOpusDemuxer.parse(slices[1].bytes)
        assertEquals(100, part0.packets.size + part1.packets.size)
        // Cut should land inside the silence window 45..53 rather than mid-speech at 60.
        assertTrue("expected cut near silence window, got ${part0.packets.size}", part0.packets.size in 45..53)
        assertTrue(part0.pages.last().isEndOfStream)
        assertTrue(part1.pages.last().isEndOfStream)
    }

    @Test
    fun summaryPromptIncludesMarksAndTranscriptTimestamps() {
        val session = MeetingSessionRecord(
            recId = 4L,
            deviceId = "PhoneAgent-0001",
            title = "架构评审",
            startedAt = "2026-12-07T10:00:00Z",
            durationMs = 120_000L,
            marks = listOf(MeetingMark(seq = 500L, tsMs = 30_000L, wallTime = "2026-12-07T10:00:30Z")),
        )
        val transcript = MeetingTranscript(
            language = "zh",
            segments = listOf(MeetingTranscriptSegment(29_000L, 35_000L, "Speaker 1", "确认采用 Ogg Opus 增量写盘。")),
        )
        val prompt = MeetingSummaryBuilder.buildPrompt(session, transcript)
        assertNotNull(prompt.systemPrompt)
        assertTrue(prompt.systemPrompt.contains("## 1. 会议概览"))
        assertTrue(prompt.systemPrompt.contains("## 5. 未决问题与后续风险"))
        assertTrue(prompt.userPrompt.contains("[00:30] 用户重点标记时刻"))
        assertTrue(prompt.userPrompt.contains("[00:29] Speaker 1: 确认采用 Ogg Opus 增量写盘。"))
    }
}
