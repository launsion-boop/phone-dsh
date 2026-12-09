// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — Meeting record metadata, ASR Keychain settings, and local `.opus` audio player.

import AVFoundation
import Foundation
import Observation
import PhoneDSH
import PhoneDSHBLE
import ProbeKit
import Security
import UIKit

struct MeetingRecordItem: Identifiable, Equatable {
    var id: String { directory.id }
    var directory: MeetingDirectory
    var session: MeetingSessionMetadata
    var hasTranscript: Bool
    var hasSummary: Bool
    var summaryPreview: String?
    var speakerCount: Int = 0
    var startedDate: Date?
}

struct MeetingASRSettings: Equatable {
    var baseURLString: String
    var model: String
    var language: String
    var hasStoredAPIKey: Bool

    static let defaultsBaseURLKey = "pdsh.meeting.asr.baseURL"
    static let defaultsModelKey = "pdsh.meeting.asr.model"
    static let defaultsLanguageKey = "pdsh.meeting.asr.language"
    static let keychainService = "dev.phone-dsh.meeting-asr"
    static let keychainAccount = "api-key"

    static func load() -> MeetingASRSettings {
        let defaults = UserDefaults.standard
        return MeetingASRSettings(
            baseURLString: defaults.string(forKey: defaultsBaseURLKey) ?? "",
            model: defaults.string(forKey: defaultsModelKey) ?? "whisper-1",
            language: defaults.string(forKey: defaultsLanguageKey) ?? "zh",
            hasStoredAPIKey: loadAPIKey() != nil
        )
    }

    static func save(baseURLString: String, model: String, language: String, apiKey: String?, clearAPIKey: Bool) {
        let defaults = UserDefaults.standard
        defaults.set(baseURLString.trimmingCharacters(in: .whitespacesAndNewlines), forKey: defaultsBaseURLKey)
        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        defaults.set(trimmedModel.isEmpty ? "whisper-1" : trimmedModel, forKey: defaultsModelKey)
        let trimmedLang = language.trimmingCharacters(in: .whitespacesAndNewlines)
        defaults.set(trimmedLang.isEmpty ? "zh" : trimmedLang, forKey: defaultsLanguageKey)

        if clearAPIKey {
            deleteAPIKey()
        } else if let apiKey, !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            storeAPIKey(apiKey.trimmingCharacters(in: .whitespacesAndNewlines))
        }
    }

    #if DEBUG
    /// Seeds Meeting ASR endpoint, model/resource ID, and API key from launch environment
    /// (`PDSH_MEETING_ASR_BASE_URL`, `PDSH_MEETING_ASR_MODEL`, `PDSH_MEETING_ASR_LANGUAGE`,
    /// `PDSH_MEETING_ASR_API_KEY`) directly into local UserDefaults + Keychain so secrets never
    /// live in source files.
    static func seedFromLaunchEnvironmentIfPresent() {
        let env = ProcessInfo.processInfo.environment
        let envURL = env["PDSH_MEETING_ASR_BASE_URL"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let envModel = env["PDSH_MEETING_ASR_MODEL"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let envLang = env["PDSH_MEETING_ASR_LANGUAGE"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let envKey = env["PDSH_MEETING_ASR_API_KEY"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !envURL.isEmpty || !envModel.isEmpty || !envKey.isEmpty else { return }

        let current = load()
        save(
            baseURLString: envURL.isEmpty ? current.baseURLString : envURL,
            model: envModel.isEmpty ? current.model : envModel,
            language: envLang.isEmpty ? current.language : envLang,
            apiKey: envKey.isEmpty ? nil : envKey,
            clearAPIKey: false
        )
    }
    #endif

    static func loadAPIKey() -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let data = result as? Data else { return nil }
        let value = String(decoding: data, as: UTF8.self)
        return value.isEmpty ? nil : value
    }

    private static func storeAPIKey(_ key: String) {
        deleteAPIKey()
        let attrs: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
            kSecValueData as String: Data(key.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(attrs as CFDictionary, nil)
    }

    private static func deleteAPIKey() {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: keychainService,
            kSecAttrAccount as String: keychainAccount,
        ]
        SecItemDelete(query as CFDictionary)
    }
}

@MainActor
@Observable
final class MeetingAudioPlayer: NSObject, @preconcurrency AVAudioPlayerDelegate {
    private(set) var playingURL: URL?
    private(set) var isPlaying = false
    private(set) var isPreparing = false
    private(set) var currentTimeSec: TimeInterval = 0
    private(set) var durationSec: TimeInterval = 0
    private(set) var playbackRate: Float = 1.0
    private(set) var playbackError: String?

    static let supportedRates: [Float] = [1.0, 1.25, 1.5, 2.0, 0.75]

    private var audioPlayer: AVAudioPlayer?
    private var avPlayer: AVPlayer?
    private var speakerToken: PhoneAudioSessionLease.SpeakerToken?
    private var progressTask: Task<Void, Never>?
    private var decodeTask: Task<Void, Never>?
    private var pendingSeek: (ms: UInt64, autoPlay: Bool)?

    func load(url: URL, fallbackDurationMs: UInt64) {
        if playingURL == url, (audioPlayer != nil || avPlayer != nil || isPreparing) {
            return
        }
        stop()
        playingURL = url
        playbackError = nil
        durationSec = TimeInterval(fallbackDurationMs) / 1000.0
        currentTimeSec = 0

        guard FileManager.default.fileExists(atPath: url.path) else {
            playbackError = "本地音频文件不存在"
            return
        }

        // Ogg Opus (.opus) is not reliably decoded or seekable by AVAudioPlayer/AVPlayer on iOS.
        // Decode & far-field boost into a cached 16 kHz PCM16 WAV off the main thread for instant,
        // sample-accurate seeking and audible far-field speech playback.
        if url.pathExtension.lowercased() == "opus" {
            isPreparing = true
            decodeTask = Task { [weak self] in
                let decodedURL = await Task.detached(priority: .userInitiated) {
                    Self.prepareCachedPlaybackWAV(from: url)
                }.value
                guard let self, !Task.isCancelled, self.playingURL == url else { return }
                self.isPreparing = false
                if let decodedURL, self.configureAVAudioPlayer(with: decodedURL) {
                    self.applyPendingSeekIfNeeded()
                    return
                }
                if self.configureAVAudioPlayer(with: url) {
                    self.applyPendingSeekIfNeeded()
                    return
                }
                let item = AVPlayerItem(url: url)
                self.avPlayer = AVPlayer(playerItem: item)
                self.applyPendingSeekIfNeeded()
            }
            return
        }

        if configureAVAudioPlayer(with: url) {
            return
        }

        // Fallback to AVPlayer for containers AVAudioPlayer cannot decode directly.
        let item = AVPlayerItem(url: url)
        avPlayer = AVPlayer(playerItem: item)
    }

    private func configureAVAudioPlayer(with fileURL: URL) -> Bool {
        guard let player = try? AVAudioPlayer(contentsOf: fileURL) else { return false }
        player.delegate = self
        player.enableRate = true
        player.rate = playbackRate
        player.prepareToPlay()
        audioPlayer = player
        if player.duration > 0 {
            durationSec = player.duration
        }
        return true
    }

    func cyclePlaybackRate() {
        let idx = Self.supportedRates.firstIndex(of: playbackRate) ?? 0
        let next = Self.supportedRates[(idx + 1) % Self.supportedRates.count]
        playbackRate = next
        if let audioPlayer {
            audioPlayer.rate = next
        }
        if let avPlayer, isPlaying {
            avPlayer.rate = next
        }
    }

    func skip(bySeconds delta: TimeInterval) {
        let clamped = min(max(0, currentTimeSec + delta), max(0, durationSec))
        seek(toMs: UInt64(clamped * 1000.0), autoPlay: isPlaying)
    }

    private func activatePlaybackSession() {
        if speakerToken == nil {
            speakerToken = try? PhoneAudioSessionLease.acquireSpeakerOutput()
        }
    }

    private func releasePlaybackSession() {
        if let token = speakerToken {
            speakerToken = nil
            PhoneAudioSessionLease.releaseSpeakerOutput(token)
        }
    }

    private func applyPendingSeekIfNeeded() {
        guard let pending = pendingSeek else { return }
        pendingSeek = nil
        seek(toMs: pending.ms, autoPlay: pending.autoPlay)
    }

    private nonisolated static func prepareCachedPlaybackWAV(from opusURL: URL) -> URL? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: opusURL.path),
              let size = attrs[.size] as? NSNumber else {
            return nil
        }
        let mtime = (attrs[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0
        let folderName = opusURL.deletingLastPathComponent().lastPathComponent
        let cacheDir = FileManager.default.temporaryDirectory.appendingPathComponent("meeting-playback-cache", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        let cacheURL = cacheDir.appendingPathComponent("\(folderName)-\(size.intValue)-\(Int(mtime))-v2.wav")
        if FileManager.default.fileExists(atPath: cacheURL.path) {
            return cacheURL
        }
        guard let oggData = try? Data(contentsOf: opusURL),
              let wavData = MeetingFarFieldAudioBoost.boostOggOpusToWavIfEligible(
                oggData,
                maxOutputBytes: 128 * 1024 * 1024
              ) else {
            return nil
        }
        do {
            try wavData.write(to: cacheURL, options: .atomic)
            return cacheURL
        } catch {
            return nil
        }
    }

    func togglePlayPause() {
        if isPreparing {
            pendingSeek = (ms: UInt64(max(0, currentTimeSec) * 1000.0), autoPlay: true)
            return
        }
        if let audioPlayer {
            if audioPlayer.isPlaying {
                audioPlayer.pause()
                isPlaying = false
                stopProgressLoop()
                releasePlaybackSession()
            } else {
                playbackError = nil
                activatePlaybackSession()
                audioPlayer.rate = playbackRate
                if audioPlayer.play() {
                    isPlaying = true
                    startProgressLoop()
                } else {
                    playbackError = "音频播放器启动失败"
                }
            }
            return
        }

        if let avPlayer {
            if isPlaying {
                avPlayer.pause()
                isPlaying = false
                stopProgressLoop()
                releasePlaybackSession()
            } else {
                playbackError = nil
                activatePlaybackSession()
                avPlayer.play()
                avPlayer.rate = playbackRate
                isPlaying = true
                startProgressLoop()
            }
            return
        }

        playbackError = "当前音频格式暂不支持直接播放"
    }

    func seek(toMs ms: UInt64, autoPlay: Bool = true) {
        let targetSec = max(0, TimeInterval(ms) / 1000.0)
        currentTimeSec = targetSec
        if isPreparing {
            pendingSeek = (ms: ms, autoPlay: autoPlay)
            return
        }
        if let audioPlayer {
            let clamped = min(targetSec, max(0, audioPlayer.duration))
            audioPlayer.currentTime = clamped
            currentTimeSec = clamped
            if autoPlay {
                playbackError = nil
                activatePlaybackSession()
                audioPlayer.rate = playbackRate
                if audioPlayer.play() {
                    isPlaying = true
                    startProgressLoop()
                }
            }
            return
        }
        if let avPlayer {
            let cmTime = CMTime(seconds: targetSec, preferredTimescale: 1000)
            avPlayer.seek(to: cmTime, toleranceBefore: .zero, toleranceAfter: .zero)
            if autoPlay {
                playbackError = nil
                activatePlaybackSession()
                avPlayer.play()
                avPlayer.rate = playbackRate
                isPlaying = true
                startProgressLoop()
            }
            return
        }
    }

    func stop() {
        decodeTask?.cancel()
        decodeTask = nil
        pendingSeek = nil
        isPreparing = false
        stopProgressLoop()
        audioPlayer?.stop()
        audioPlayer = nil
        avPlayer?.pause()
        avPlayer = nil
        isPlaying = false
        currentTimeSec = 0
        releasePlaybackSession()
    }

    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        isPlaying = false
        currentTimeSec = 0
        stopProgressLoop()
        releasePlaybackSession()
    }

    private func startProgressLoop() {
        stopProgressLoop()
        progressTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(200))
                guard let self, !Task.isCancelled else { break }
                if let audioPlayer = self.audioPlayer {
                    self.currentTimeSec = audioPlayer.currentTime
                    if audioPlayer.duration > 0 { self.durationSec = audioPlayer.duration }
                    self.isPlaying = audioPlayer.isPlaying
                } else if let avPlayer = self.avPlayer {
                    let sec = CMTimeGetSeconds(avPlayer.currentTime())
                    if sec.isFinite && sec >= 0 { self.currentTimeSec = sec }
                    if let itemDuration = avPlayer.currentItem?.duration {
                        let d = CMTimeGetSeconds(itemDuration)
                        if d.isFinite && d > 0 { self.durationSec = d }
                    }
                    if let error = avPlayer.currentItem?.error {
                        self.playbackError = "播放失败：\(error.localizedDescription)"
                        self.isPlaying = false
                        break
                    }
                }
            }
        }
    }

    private func stopProgressLoop() {
        progressTask?.cancel()
        progressTask = nil
    }
}
