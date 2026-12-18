// SPDX-License-Identifier: MIT
import Foundation
import Observation
import PhoneDSH
import PhoneDSHSSH
import SwiftUI
import UniformTypeIdentifiers

struct SavedSSHConnection: Codable, Identifiable, Hashable {
    var id = UUID().uuidString
    var alias = ""
    var host = ""
    var port = 22
    var username = ""
    var usePrivateKey = false
    var trustedHostKey = ""
}

private struct SSHSecrets: Codable {
    var password = ""
    var privateKey = ""
    var passphrase = ""
}

@MainActor @Observable final class SSHSettingsStore {
    static let shared = SSHSettingsStore()
    private(set) var connections: [SavedSSHConnection]
    private let defaultsKey = "phone-dsh.ssh.connections.v1"
    private let secrets = KeychainModelProviderSecretStore(service: "dev.phone-dsh.probe.ssh")

    init() {
        connections = UserDefaults.standard.data(forKey: defaultsKey)
            .flatMap { try? JSONDecoder().decode([SavedSSHConnection].self, from: $0) } ?? []
    }

    fileprivate func credentials(for connection: SavedSSHConnection) throws -> SSHSecrets {
        guard let secret = try secrets.secret(for: connection.id) else { return SSHSecrets() }
        return try JSONDecoder().decode(SSHSecrets.self, from: Data(secret.utf8))
    }

    fileprivate func save(_ connection: SavedSSHConnection, credentials: SSHSecrets) throws {
        guard connection.alias.range(of: #"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$"#, options: .regularExpression) != nil,
              !connection.host.isEmpty, !connection.host.contains(where: { $0.isWhitespace }),
              !connection.username.isEmpty, (1...65535).contains(connection.port), !connection.trustedHostKey.isEmpty else {
            throw SSHFailure("请填写连接别名、地址、用户名，并确认服务器指纹。")
        }
        guard !connections.contains(where: { $0.id != connection.id && $0.alias == connection.alias }) else { throw SSHFailure("连接别名已存在。") }
        var next = connections.filter { $0.id != connection.id }
        next.append(connection)
        let data = try JSONEncoder().encode(next)
        try secrets.setSecret(String(decoding: JSONEncoder().encode(credentials), as: UTF8.self), for: connection.id)
        UserDefaults.standard.set(data, forKey: defaultsKey)
        connections = next
    }

    func remove(_ offsets: IndexSet) throws {
        var next = connections
        for index in offsets.sorted(by: >) {
            try secrets.deleteSecret(for: next[index].id)
            next.remove(at: index)
        }
        UserDefaults.standard.set(try JSONEncoder().encode(next), forKey: defaultsKey)
        connections = next
    }

    func list() -> String {
        if connections.isEmpty { return "No saved SSH connections. Add a connection in Settings → SSH." }
        return connections.map { "\($0.alias)\t\($0.username)@\($0.host):\($0.port)" }.joined(separator: "\n")
    }

    func resolve(_ destination: String) throws -> SSHConnection {
        let matches = connections.filter {
            $0.alias == destination || $0.host == destination || "\($0.username)@\($0.host)" == destination
                || "\($0.username)@[\($0.host)]" == destination || "[\($0.host)]" == destination
        }
        guard matches.count == 1, let profile = matches.first else { throw SSHFailure("Unknown or ambiguous SSH connection. Use ssh --list and a saved alias.") }
        let credential = try credentials(for: profile)
        return SSHConnection(host: profile.host, port: profile.port, username: profile.username,
            password: profile.usePrivateKey ? "" : credential.password,
            privateKey: profile.usePrivateKey ? credential.privateKey : "", passphrase: credential.passphrase,
            trustedHostKey: profile.trustedHostKey)
    }
}

struct SSHSettingsPage: View {
    @State private var store = SSHSettingsStore.shared
    @State private var error: String?
    var body: some View {
        List {
            Section {
                ForEach(store.connections) { connection in
                    NavigationLink { SSHConnectionEditor(connection: connection) } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(connection.alias)
                            Text("\(connection.username)@\(connection.host):\(connection.port)").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }.onDelete { offsets in
                    do { try store.remove(offsets) } catch { self.error = error.localizedDescription }
                }
                NavigationLink("添加连接") { SSHConnectionEditor(connection: SavedSSHConnection()) }
            }
            if let error { Text(error).foregroundStyle(.red) }
        }
        .navigationTitle("SSH")
        .trackDebugPage("ssh_settings_page")
    }
}

struct SSHConnectionEditor: View {
    @State var connection: SavedSSHConnection
    @State private var credentials = SSHSecrets()
    @State private var error: String?
    @State private var pendingKey: String?
    @State private var confirmingKey = false
    @State private var busy = false
    @State private var decryptingKey = false
    @State private var importingKey = false
    @State private var saveTask: Task<Void, Never>?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        Form {
            Section("连接") {
                TextField("别名，例如 my-server", text: $connection.alias)
                TextField("服务器地址", text: $connection.host)
                TextField("端口", value: $connection.port, format: .number.grouping(.never)).keyboardType(.numberPad)
                TextField("用户名", text: $connection.username)
            }.textInputAutocapitalization(.never).autocorrectionDisabled()
            Section("认证") {
                Toggle("使用私钥", isOn: $connection.usePrivateKey)
                if connection.usePrivateKey {
                    SecureField("OpenSSH 私钥（推荐 Ed25519）", text: $credentials.privateKey)
                    Button("从文件导入私钥") { importingKey = true }.disabled(decryptingKey)
                    SecureField("私钥口令（可选）", text: $credentials.passphrase)
                } else { SecureField("密码", text: $credentials.password) }
            }.textInputAutocapitalization(.never).autocorrectionDisabled()
            Section("服务器指纹") {
                if !connection.trustedHostKey.isEmpty {
                    Text(SSHConnection.fingerprint(of: connection.trustedHostKey))
                        .font(.caption.monospaced()).textSelection(.enabled)
                }
                Button(busy ? "正在读取…" : "读取并核对指纹") { inspect() }.disabled(busy || decryptingKey)
            }
            if decryptingKey {
                HStack(spacing: 8) {
                    ProgressView()
                    Text(NativeText("正在解密密钥…", "Decrypting key…"))
                        .foregroundStyle(.secondary)
                }
            }
            if let error { Text(error).foregroundStyle(.red) }
        }
        .navigationTitle(connection.alias.isEmpty ? "添加 SSH 连接" : connection.alias)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button {
                    save()
                } label: {
                    Image(systemName: "checkmark")
                }
                .disabled(busy || decryptingKey || connection.trustedHostKey.isEmpty)
                .accessibilityLabel(NativeText("保存", "Save"))
            }
        }
        .task {
            guard SSHSettingsStore.shared.connections.contains(where: { $0.id == connection.id }) else {
                return
            }
            do { credentials = try SSHSettingsStore.shared.credentials(for: connection) }
            catch { self.error = error.localizedDescription }
        }
        .onDisappear {
            saveTask?.cancel()
            saveTask = nil
        }
        .fileImporter(isPresented: $importingKey, allowedContentTypes: [.data]) { result in
            do {
                let url = try result.get()
                let access = url.startAccessingSecurityScopedResource()
                defer { if access { url.stopAccessingSecurityScopedResource() } }
                let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
                guard size <= 65_536 else { throw SSHFailure("私钥文件过大。") }
                credentials.privateKey = try String(contentsOf: url, encoding: .utf8)
            } catch { self.error = error.localizedDescription }
        }
        .onChange(of: connection.host) { _, _ in connection.trustedHostKey = ""; pendingKey = nil }
        .onChange(of: connection.port) { _, _ in connection.trustedHostKey = ""; pendingKey = nil }
        .alert("确认服务器指纹", isPresented: $confirmingKey) {
            Button("取消", role: .cancel) { pendingKey = nil }
            Button("确认并信任") { connection.trustedHostKey = pendingKey ?? ""; pendingKey = nil }
        } message: { Text(pendingKey.map(SSHConnection.fingerprint) ?? "") }
        .trackDebugPage("ssh_connection_editor")
    }

    private func save() {
        error = nil
        let startedAt = Date()
        DebugTelemetry.action("ssh", "save_connection", fields: [
            "auth": connection.usePrivateKey ? "private_key" : "password",
            "port": connection.port,
        ])
        guard connection.usePrivateKey ? !credentials.privateKey.isEmpty : !credentials.password.isEmpty else {
            self.error = SSHFailure("请填写密码或私钥。").localizedDescription
            DebugTelemetry.result("ssh", "save_connection", ok: false, error: "missing_credentials")
            return
        }
        var saved = credentials
        if connection.usePrivateKey {
            saved.password = ""
            let snapshotConnection = connection
            let rawKey = saved.privateKey
            let passphrase = saved.passphrase
            decryptingKey = true
            saveTask?.cancel()
            saveTask = Task {
                defer {
                    decryptingKey = false
                    saveTask = nil
                }
                do {
                    _ = try await SSHPrivateKeyLoader.loadAsync(rawKey, passphrase: passphrase)
                    try Task.checkCancellation()
                    try SSHSettingsStore.shared.save(snapshotConnection, credentials: saved)
                    DebugTelemetry.result("ssh", "save_connection", ok: true,
                                          durationMs: DebugTelemetry.ms(since: startedAt),
                                          fields: ["auth": "private_key"])
                    dismiss()
                } catch is CancellationError {
                    DebugTelemetry.result("ssh", "save_connection", ok: false, error: "cancelled")
                    return
                } catch {
                    self.error = error.localizedDescription
                    DebugTelemetry.result("ssh", "save_connection", ok: false,
                                          durationMs: DebugTelemetry.ms(since: startedAt),
                                          error: error.localizedDescription)
                }
            }
        } else {
            saved.privateKey = ""
            saved.passphrase = ""
            do {
                try SSHSettingsStore.shared.save(connection, credentials: saved)
                DebugTelemetry.result("ssh", "save_connection", ok: true,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      fields: ["auth": "password"])
                dismiss()
            } catch {
                self.error = error.localizedDescription
                DebugTelemetry.result("ssh", "save_connection", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription)
            }
        }
    }

    private func inspect() {
        busy = true; error = nil
        let host = connection.host, port = connection.port
        let startedAt = Date()
        DebugTelemetry.action("ssh", "host_key_inspect", fields: [
            "port": port,
            "auth": connection.usePrivateKey ? "private_key" : "password",
        ])
        Task {
            defer { busy = false }
            do {
                let key = try await SSHConnection.inspectHostKey(host: host, port: port)
                guard connection.host == host, connection.port == port else { return }
                pendingKey = key; confirmingKey = true
                DebugTelemetry.result("ssh", "host_key_inspect", ok: true,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      fields: ["port": port])
            } catch {
                self.error = error.localizedDescription
                DebugTelemetry.result("ssh", "host_key_inspect", ok: false,
                                      durationMs: DebugTelemetry.ms(since: startedAt),
                                      error: error.localizedDescription,
                                      fields: ["port": port])
            }
        }
    }
}
