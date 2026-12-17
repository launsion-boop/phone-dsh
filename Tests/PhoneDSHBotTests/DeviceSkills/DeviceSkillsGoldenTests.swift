// SPDX-License-Identifier: MIT
// spec/device/v1/device-skills.md §6: the shared vectors judge the real skill
// parser, device-response parser, resolver and persona renderer.

import Foundation
import XCTest
@testable import PhoneDSHBot

final class DeviceSkillsGoldenTests: XCTestCase {
    private var root: URL {
        URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    }

    private func golden() throws -> [String: Any] {
        let data = try Data(contentsOf: root.appendingPathComponent("spec/device/v1/golden/device-skills.json"))
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private func cases(_ key: String) throws -> [[String: Any]] {
        try XCTUnwrap(golden()[key] as? [[String: Any]])
    }

    private var kind: String { "metalio-eink4" }

    func testValidation() throws {
        let all = try cases("validation")
        XCTAssertGreaterThan(all.count, 20)
        for c in all {
            let expect = try XCTUnwrap(c["expectValid"] as? Bool)
            XCTAssertEqual(DeviceSkill.parse(c["skill"], source: .device) != nil, expect, "\(c["name"]!)")
        }
    }

    func testDeviceResponses() throws {
        for c in try cases("responses") {
            let got = DeviceSkills.parseDeviceResponse(c["response"], kind: kind)
                .map { ["id": $0.id, "version": $0.version] }
            let want = try XCTUnwrap(c["expect"] as? [[String: String]])
            XCTAssertEqual(got, want, "\(c["name"]!)")
            XCTAssertTrue(DeviceSkills.parseDeviceResponse(c["response"], kind: kind).allSatisfy { $0.source == .device })
        }
    }

    func testResponseTextPath() {
        let skill = #"{"id":"eink-app-design","version":"1.2.0","title":"t","targets":["metalio-eink4"],"body":"b"}"#
        XCTAssertEqual(DeviceSkills.parseDeviceResponse(text: #"{"v":1,"skills":[\#(skill)]}"#, kind: kind).map(\.version), ["1.2.0"])
        XCTAssertEqual(DeviceSkills.parseDeviceResponse(text: #"{"v":1.0,"skills":[\#(skill)]}"#, kind: kind), [])
        XCTAssertEqual(DeviceSkills.parseDeviceResponse(text: #"{"v":true,"skills":[\#(skill)]}"#, kind: kind), [])
        XCTAssertEqual(DeviceSkills.parseDeviceResponse(text: "not json", kind: kind), [])
        XCTAssertEqual(DeviceSkills.parseDeviceResponse(text: String(repeating: " ", count: 64 * 1024 + 1), kind: kind), [])
    }

    func testResolution() throws {
        for c in try cases("resolution") {
            let builtin = try (c["builtin"] as? [Any] ?? []).map { try XCTUnwrap(DeviceSkill.parse($0, source: .builtin)) }
            let device = try (c["device"] as? [Any] ?? []).map { try XCTUnwrap(DeviceSkill.parse($0, source: .device)) }
            let got = DeviceSkills.resolve(builtin: builtin, device: device, kind: kind)
                .map { ["id": $0.id, "version": $0.version, "source": $0.source.rawValue] }
            XCTAssertEqual(got, try XCTUnwrap(c["expect"] as? [[String: String]]), "\(c["name"]!)")
        }
    }

    func testRendering() throws {
        for c in try cases("rendering") {
            let skills = try (c["skills"] as? [[String: Any]] ?? []).map { entry -> DeviceSkill in
                let source = try XCTUnwrap(DeviceSkill.Source(rawValue: try XCTUnwrap(entry["source"] as? String)))
                return try XCTUnwrap(DeviceSkill.parse(entry["skill"], source: source))
            }
            let got = DeviceSkills.render(base: try XCTUnwrap(c["base"] as? String), skills: skills,
                                          budget: try XCTUnwrap(c["budget"] as? Int))
            XCTAssertEqual(got, try XCTUnwrap(c["expect"] as? String), "\(c["name"]!)")
        }
    }

    func testEmbeddedBuiltinsEqualSpecFiles() throws {
        let dir = root.appendingPathComponent("spec/device/v1/skills")
        let files = try FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }
        XCTAssertEqual(files.count, BuiltinDeviceSkills.all.count)
        for file in files {
            let obj = try JSONSerialization.jsonObject(with: Data(contentsOf: file))
            let spec = try XCTUnwrap(DeviceSkill.parse(obj, source: .builtin), file.lastPathComponent)
            XCTAssertEqual(BuiltinDeviceSkills.all.first { $0.id == spec.id }, spec, file.lastPathComponent)
        }
    }

    func testMetalioPersonaFitsGuideAndBuiltinSkill() async throws {
        let decorated = DeviceSkills.decorate(
            persona: MetalioAuthoringGuide.decorate(
                persona: { _, _, _ in "你的名字是Metalio 墨水屏。用户问起名字时如实回答。" },
                isMetalioBot: { _ in true }),
            kind: { _ in DeviceSkills.kind(forBindingKey: "metalio:abc") },
            deviceSkills: { _ in [] })
        let text = try await decorated("bot", "s", .chat)
        XCTAssertTrue(text.contains("【Metalio 墨水屏"))
        XCTAssertTrue(text.contains("## 墨水屏应用美学与显示效果（eink-app-design v1.1.0，来源：内置）"))
        XCTAssertLessThanOrEqual(text.unicodeScalars.count, DeviceSkills.personaBudget)
    }

    func testNewerDeviceSkillReplacesBuiltinInPersona() async throws {
        let newer = try XCTUnwrap(DeviceSkill.parse([
            "id": "eink-app-design", "version": "1.2.0", "title": "设备版美学",
            "targets": ["metalio-eink4"], "body": "设备给的新规则",
        ], source: .device))
        let decorated = DeviceSkills.decorate(
            persona: { _, _, _ in "base" },
            kind: { _ in "metalio-eink4" },
            deviceSkills: { _ in [newer] })
        let text = try await decorated("bot", "s", .chat)
        XCTAssertTrue(text.contains("## 设备版美学（eink-app-design v1.2.0，来源：设备）\n设备给的新规则"))
        XCTAssertFalse(text.contains("来源：内置"))
    }

    func testBotWithoutKindIsUnchanged() async throws {
        let decorated = DeviceSkills.decorate(
            persona: { _, _, _ in "base" }, kind: { _ in nil }, deviceSkills: { _ in [] })
        let text = try await decorated("bot", "s", .chat)
        XCTAssertEqual(text, "base")
        XCTAssertNil(DeviceSkills.kind(forBindingKey: "xiaozhi:1"))
    }

    func testCacheIsPerNormalizedDevice() async {
        let cache = DeviceSkillCache()
        await cache.store(BuiltinDeviceSkills.all, forDevice: " ABC ")
        let stored = await cache.skills(forDevice: "abc")
        XCTAssertEqual(stored.count, 1)
        await cache.remove(device: "Abc")
        let removed = await cache.skills(forDevice: "abc")
        XCTAssertEqual(removed, [])
    }
}
