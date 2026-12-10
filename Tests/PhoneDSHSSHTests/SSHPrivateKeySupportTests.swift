// SPDX-License-Identifier: MIT
import CryptoKit
import Foundation
import NIO
@preconcurrency import NIOSSH
import XCTest
@testable import PhoneDSHSSH

final class SSHPrivateKeySupportTests: XCTestCase {
    // MARK: - Fixed Known-Answer Test (KAT) Fixtures (Offline ssh-keygen)

    private static let katPassphrase = "pdsh-kat-passphrase-2026"

    private static let pemDashes = String(repeating: "-", count: 5)

    private static func wrapOpenSSHKey(_ base64Body: String) -> String {
        "\(pemDashes)BEGIN OPENSSH PRIVATE KEY\(pemDashes)\n\(base64Body)\n\(pemDashes)END OPENSSH PRIVATE KEY\(pemDashes)\n"
    }

    // Unencrypted OpenSSH Ed25519 (cipher=none, kdf=none).
    private static let ed25519PlainBase64 =
        "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW" +
        "QyNTUxOQAAACAVJNWY4UZm+oLuRUVo+OPt79FWV7g9feAMeuYPX8jbFwAAAKA9QaaePUGm" +
        "ngAAAAtzc2gtZWQyNTUxOQAAACAVJNWY4UZm+oLuRUVo+OPt79FWV7g9feAMeuYPX8jbFw" +
        "AAAEBl/wzE/0wcbvzZwY6Nkvpdj7uC1vJYOfnv2TIzD2u5QhUk1ZjhRmb6gu5FRWj44+3v" +
        "0VZXuD194Ax65g9fyNsXAAAAGHBkc2gta2F0QGV4YW1wbGUuaW52YWxpZAECAwQF"
    private static let ed25519PlainPublicKeyBase64 = "FSTVmOFGZvqC7kVFaPjj7e/RVle4PX3gDHrmD1/I2xc="

    // Encrypted OpenSSH Ed25519 (aes256-ctr + bcrypt 4 rounds).
    private static let ed25519EncryptedAES256R4Base64 =
        "b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABCKkEnOrE" +
        "7QuVNmmZYaLdeXAAAABAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIMrrEYZaba/VMPT+" +
        "b73hkwxYsTJQob7r1HkZEq93oayBAAAAoMEXhAs7HDs+h32ZMZuq7Wgc6NgDrRkKOkCY1Z" +
        "HzP8Huv/PUVjOx5EnUDl8RmKwn+WDAMNwLrFCcjQVf3xZgHN6PCgW5lPuot88rM2WMbP2h" +
        "cQZqN5rWWWYaods8oUiemJW4ekyyuVD/3DizFt94omI3bFOQKxfps2ePmz9asiTOhuPt+x" +
        "Dz0k0bpX1jCZqp+KyPQs3oPgqLXosS6RVV9co="
    private static let ed25519EncryptedAES256R4PublicKeyBase64 = "yusRhlptr9Uw9P5vveGTDFixMlChvuvUeRkSr3ehrIE="

    // Encrypted OpenSSH Ed25519 (aes128-ctr + bcrypt 4 rounds).
    private static let ed25519EncryptedAES128R4Base64 =
        "b3BlbnNzaC1rZXktdjEAAAAACmFlczEyOC1jdHIAAAAGYmNyeXB0AAAAGAAAABBDY06xG9" +
        "SHAFBiXPiMugOPAAAABAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIJBToxYj1WLhT7yz" +
        "bxU/q/db3qT3h97Ah0LSSdh/wYY/AAAAoPg6uNTtQOGtiazWGsaqGOORQr2ItgN6O5EFnV" +
        "lg+qrSCyF6AAW6J4SqVNVSOISWVUpL7eAotVUNKcrngaovHhxdVqP+D/EIlySWYj871m+p" +
        "uaiYHN1TtnUaJaVUxkR8R0nh9zqyYPZNoX6vhMAck6XnaBOquG3KSt7itAfWTxMmjX6WFI" +
        "C2j95CvdNYnLcxMoM5B8HyyGzox3MxHcgNezc="
    private static let ed25519EncryptedAES128R4PublicKeyBase64 = "kFOjFiPVYuFPvLNvFT+r91vepPeH3sCHQtJJ2H/Bhj8="

    // Encrypted OpenSSH Ed25519 at Citadel 0.12.0's exact upper boundary (aes256-ctr + bcrypt 31 rounds).
    private static let ed25519EncryptedAES256R31Base64 =
        "b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABBP9RB4Bl" +
        "rm6k5IHwNG5ItfAAAAHwAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIOLdlDAlWm82wyQ8" +
        "iE/AsMxSL135eWIVWsY7E0dFqohbAAAAoAyU181SbV6J+GJ7nXfQJCf+nnvZYiSPRfOseb" +
        "RW+IClPEW2BAIFzmyVjfXwWeQFoVrZhRfGPthYkOlYdaQ0UGgG3uUSJLcFdFXiPYmMvDY/" +
        "sqJOltFWKLGHhk9aDVRikic4FzZVco/K+hF1O0y4PTHS01SB6P+GZb5BUMK74ppb78u81a" +
        "xQMj/t9lz5LNpsr2tmYJ0xAMXUVEOU5IVElIM="
    private static let ed25519EncryptedAES256R31PublicKeyBase64 = "4t2UMCVabzbDJDyIT8CwzFIvXfl5YhVaxjsTR0WqiFs="

    // Encrypted OpenSSH Ed25519 one round above Citadel 0.12.0's limit (aes256-ctr + bcrypt 32 rounds).
    private static let ed25519EncryptedAES256R32Base64 =
        "b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABAZNeXAO0" +
        "+4jFsu5cg2ybcSAAAAIAAAAAEAAAAzAAAAC3NzaC1lZDI1NTE5AAAAIKNq8gpInoAfl9lx" +
        "jjxQfHJSKVNOTlwdYuP59YYRDDaiAAAAoIDyOwPAN0PBBPJb2sspOSbL0QXSRtEYo9hc2l" +
        "Dx52UQyzCl6RALWU7wMNlxQ40n1ICYQlBSfDy7eq0TsK6XongxQI0cNFbUXphuCj+HXUzA" +
        "q/SOU8SOTJSSndJ5lU6f96GuvA5WeoW6NAWXUZQ61LQ7JAMFdyCbMr1MqvHo1SpaLFnBSp" +
        "AA0rTkSVA6vwjML8ixo9qHRywPaL/CuSo9Ew8="

    // Unencrypted OpenSSH ECDSA P-256 (cipher=none, kdf=none).
    private static let ecdsaP256PlainBase64 =
        "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAaAAAABNlY2RzYS" +
        "1zaGEyLW5pc3RwMjU2AAAACG5pc3RwMjU2AAAAQQRbk3DtaaEuokdcup3B6uJZuAnwD06m" +
        "3cm29pBkYRa2lQBBGxKxpMdPiw8WMMi97Xtjdj1XF+UnKHvIaa2aeVRIAAAAsA9qta0Par" +
        "WtAAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBFuTcO1poS6iR1y6" +
        "ncHq4lm4CfAPTqbdybb2kGRhFraVAEEbErGkx0+LDxYwyL3te2N2PVcX5Scoe8hprZp5VE" +
        "gAAAAgc+6MAvsN7+A6oaHdhaJjQYVovGej5bcb3T5NZU+VDbAAAAAYcGRzaC1rYXRAZXhh" +
        "bXBsZS5pbnZhbGlk"
    private static let ecdsaP256PlainX963Base64 = "BFuTcO1poS6iR1y6ncHq4lm4CfAPTqbdybb2kGRhFraVAEEbErGkx0+LDxYwyL3te2N2PVcX5Scoe8hprZp5VEg="

    // Encrypted OpenSSH ECDSA P-256 (aes256-ctr + bcrypt 4 rounds) — unsupported by upstream Citadel.
    private static let ecdsaP256EncryptedR4Base64 =
        "b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABCw/D4ZRq" +
        "EICmEeVOZkbKbTAAAABAAAAAEAAABoAAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlz" +
        "dHAyNTYAAABBBC6RSymFcFxSgE5aB2wNNnDqP6UBp/mD4gvinsPqpcSL9YikKfslycZM5T" +
        "WsDwycY2UjjHPpuy/86ywUUeIQdvsAAACw91ho5Fj3WTVlehDMc3CX97pmbSdOiyeKOQZk" +
        "ZYWePl55nUsGjVRm5nn1dWUg+phHykYSzgp6NFd6jK/8cKMD9jZ6tHns7je8xjRq+348dL" +
        "Ij42hi7rfvP8svAcs66l2Z0yGVbjEei71bjV8Dx/ohyzvOlCv8Wmi9eS/SR1ufFWdY8uZl" +
        "ax7M/uvESojKVVreVSiKrmk4XHs34MT2jxStzcL0TrXgYEAs4xO/MokXyAE="

    // Unencrypted OpenSSH RSA 2048-bit.
    private static let rsa2048PlainBase64 =
        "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"

    // Encrypted OpenSSH RSA 2048-bit (aes256-ctr + bcrypt 16 rounds = recommendedBcryptRounds).
    private static let rsa2048EncryptedR16Base64 =
        "b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0AAAAGAAAABDhuCbMN3" +
        "H9L3rC5wOANsgQAAAAEAAAAAEAAAEXAAAAB3NzaC1yc2EAAAADAQABAAABAQDOpdmzw5eM" +
        "H8x1o3GhnOCTdXRWJ6qP1VKxduMoYDJMkojDOSfgxcmPelkfHWsuSAMFg8ECEtr5LOa+AC" +
        "2Md7sKE0sqE3GrRljzLxFH2EmYeW4B6E4llby+n3H8cucaKKcKDeWYsF5WWYNTcVKTI0av" +
        "j/Kz78e2jmRHQow+99ljUJ3H1ek5IJYPqe9nuezUIhSeYcl3uvCF44r3oZGKnrR8I5mfE6" +
        "d7YvRKjufhhpsjLDV5gj9YJz6gW5EKd8aZAjBKZpIOg7+Y9BSUXNS7TZhCYH63eRl+TWZt" +
        "FjB6H3g/qaqOHbZvPH9/sACoyruXvSygTXNQxcwXgNWgEoY2zmUBAAAD0GyV5827BtQswr" +
        "0n0nfT/U8lvl2OU7SnLBV9DtwQb6bzVVfa1zdRB23sDV+LeCfjNVzwoorLNVdwM9qx9RTj" +
        "yeT7mG0S6ShMz372W/YeR31Pa3LjSatraJfxPaEQDzOGpgR7g74ncJdcUAdAZm0dCPVJlN" +
        "4ZsIpBdieFkyX/OXZ0nIYz5wGJf4PUWZWZp1lloVkpHFtjIYn5VdN90b8Z6nG+ASm2DDAY" +
        "aovyL/oD50fzC40MepOcH0Z8AqqoZKJHslAtxFewY8DigA6DPIVWN2uzgxPqu1iKr0kbb0" +
        "exIhWyOaqrs3qQEckkC3jh7yYeI0DLFPONsec/tgHGMbrqz/LQDjY8fCxqstlV2qqx75sk" +
        "7KuPYGIXq9HhxajTzuF+5Lb82xdFOVhS4ypLAZMGe91i64RURD10eJO9UgDvbt6Mjh5Q+T" +
        "mtQWAKvglvUeCG0V2dt/a85FiaF8+InCptKXKtr9v7D4/pWh4Jt8Ofr9jZfuJcRmvEeQD+" +
        "qE1yzsAV2rDJmHq2REzSc2qQEjm1gnkExTXWNSIulcmImu5xOJsVJBr75zumap10ADYiVe" +
        "7p68zPZsJ541Mjkkk+yTT0bVgWhOYySiXzNBmfp0SmpzCnAArhLY7MvL77w5HJchlnvIO/" +
        "S0K6ZyDz1gD9Kq/y4OP7Rm+gQo1x1+Y2LeWMver782VMJhdJTay3wzFADbgeBuaf9lYeKM" +
        "O8JDXYyACDtsX2iAEuC+SgK5QgQqTwwNUHUoOz3DoakMyh33MAtW2vLMHdHFokZu0ZOJzW" +
        "eUpScTj+Ii/tS1JawQHwwMzB5sI/p/w3DAQgn+U/LxI0VwWqGSPtggGnLXWbFnNOMpLbGn" +
        "HSrQLThnr9uQkD573W5fV5x9/WBd5abpVXt32Lary48v5z/LBxvopc+7lzT2Fo7qfrVKzP" +
        "9NKZIhISdPj2FzRsHyhlhm1opjf4C0zysoNZQsgitvWsT7C2uA8zLSzk8qDffpgnuTfCyV" +
        "ED0aOas/IhkiCl6DlSUOE4tVofx/R3LM1aY7wPV+GP8IrpZo3iugzw6LL2WkWTnm5c7aPD" +
        "otR82ZMD1P3AxE80NhWnCOGbB6YEJacUXNMlM8FbCdf2ilVa3w9P3D2Tara6FF1cC8BshQ" +
        "rKnhaKi/d8SIhA5KjefiqPGY4rhF6EFOjENDPusYZ1E4l9Bzxsxq4mysdQZSooHBuJ45Yh" +
        "RwsFoXOnJlYQsyhQguSq5An0h9FrFvCAJNrPz3c5ESPMDL13A/B+8z2cAOCNyBvio5wKJ7" +
        "MTdplCBEzy8vMzAw70QvJ+IIGOyf4="

    // Unencrypted OpenSSH RSA 1024-bit (below minimumRSABits = 2048).
    private static let rsa1024WeakBase64 =
        "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAlwAAAAdzc2gtcn" +
        "NhAAAAAwEAAQAAAIEA4v/EU/KFYxGlaTlSGA6glXaBxyHG+nCzTBgnl5f3+ceVMdj6Bdx0" +
        "rv0sFSOKEI66UUnSJKPNNMcMubJ/IxvcCB+su08ILJyczueJoAI7+86l4CpW4Oc4oKMxEN" +
        "9XhJoFDYOYWuaWg0K8IfvSZltqivi+wt3TM5fRn4iC2KAMPTcAAAIQhI9lvISPZbwAAAAH" +
        "c3NoLXJzYQAAAIEA4v/EU/KFYxGlaTlSGA6glXaBxyHG+nCzTBgnl5f3+ceVMdj6Bdx0rv" +
        "0sFSOKEI66UUnSJKPNNMcMubJ/IxvcCB+su08ILJyczueJoAI7+86l4CpW4Oc4oKMxEN9X" +
        "hJoFDYOYWuaWg0K8IfvSZltqivi+wt3TM5fRn4iC2KAMPTcAAAADAQABAAAAgGI62/KX2D" +
        "Duye2m6GeQrN0A01ggvcJSUsRzD28CTETCoUVY55jxtWykEhdzsaNIoEfc8hr45ywXluIk" +
        "4++Fdskch4h3H3OKBPXuytAqp+kaH3iYxojmWzLWHMoOowUEJ23ONj2nrZ7Ae5PqN4A/3f" +
        "lIzc3VFH/LYnrHBbPUxk6BAAAAQBKnt9g92CVlU/trXaiO7k+q09r58Yn0gFVMdwedCon4" +
        "ckChQFIMRt9EL/Bschs5QnIKvaIfIY1TYT5aaJ8X5REAAABBAPLyqonUHNCebHkLc9qBed" +
        "wAPn5n/Z/8z80UMfQ2LrRV2B1GpLhA99R/kdQ8Mp/eiuCy0lBwdhZrHrALJhyFik8AAABB" +
        "AO8xwHrlQHTBEy21tvldwBsncs1gUkzB1bww8eFDY0Oq26iTUdJgLKFX5IVcxPYg999d19" +
        "Q0/AtPMdRY1gVZLJkAAAAYcGRzaC1rYXRAZXhhbXBsZS5pbnZhbGlkAQID"

    // MARK: - Single Authoritative Constants

    func testAuthoritativeLimitsMatchUpstreamCitadel0120() {
        XCTAssertEqual(SSHPrivateKeySupport.maxSupportedBcryptRounds, 31)
        XCTAssertEqual(SSHPrivateKeyLoader.maxSupportedBcryptRounds, SSHPrivateKeySupport.maxSupportedBcryptRounds)
        XCTAssertLessThanOrEqual(
            SSHPrivateKeySupport.recommendedBcryptRounds,
            SSHPrivateKeySupport.maxSupportedBcryptRounds
        )
        XCTAssertEqual(SSHPrivateKeySupport.minimumRSABits, 2048)
        XCTAssertEqual(SSHPrivateKeyLoader.minimumRSABitLength, SSHPrivateKeySupport.minimumRSABits)
    }

    // MARK: - Unencrypted Keys (Ed25519, ECDSA OpenSSH + PEM, RSA)

    func testLoadsPEMECDSAKeysForAllNISTCurves() throws {
        let p256 = P256.Signing.PrivateKey()
        let p384 = P384.Signing.PrivateKey()
        let p521 = P521.Signing.PrivateKey()

        let resolved256 = try SSHPrivateKeyLoader.load(p256.pemRepresentation)
        XCTAssertEqual(resolved256.algorithmName, "ecdsa-sha2-nistp256")
        XCTAssertTrue(resolved256.isModern)

        let resolved384 = try SSHPrivateKeyLoader.load(p384.pemRepresentation)
        XCTAssertEqual(resolved384.algorithmName, "ecdsa-sha2-nistp384")
        XCTAssertTrue(resolved384.isModern)

        let resolved521 = try SSHPrivateKeyLoader.load(p521.pemRepresentation)
        XCTAssertEqual(resolved521.algorithmName, "ecdsa-sha2-nistp521")
        XCTAssertTrue(resolved521.isModern)
    }

    func testLoadsFixedUnencryptedOpenSSHKATsForEd25519ECDSAAndRSA() throws {
        // Ed25519 unencrypted KAT -> upstream Citadel
        let ed = try SSHPrivateKeyLoader.load(Self.wrapOpenSSHKey(Self.ed25519PlainBase64))
        XCTAssertEqual(ed.algorithmName, "ssh-ed25519")
        XCTAssertTrue(ed.isModern)
        if case .ed25519(let key) = ed {
            XCTAssertEqual(key.publicKey.rawRepresentation.base64EncodedString(), Self.ed25519PlainPublicKeyBase64)
        } else {
            XCTFail("Expected .ed25519 key")
        }

        // ECDSA P-256 unencrypted OpenSSH KAT -> CryptoKit
        let ecdsa = try SSHPrivateKeyLoader.load(Self.wrapOpenSSHKey(Self.ecdsaP256PlainBase64))
        XCTAssertEqual(ecdsa.algorithmName, "ecdsa-sha2-nistp256")
        XCTAssertTrue(ecdsa.isModern)
        if case .p256(let key) = ecdsa {
            XCTAssertEqual(key.publicKey.x963Representation.base64EncodedString(), Self.ecdsaP256PlainX963Base64)
        } else {
            XCTFail("Expected .p256 key")
        }

        // RSA 2048-bit unencrypted KAT -> upstream Citadel
        let rsa = try SSHPrivateKeyLoader.load(Self.wrapOpenSSHKey(Self.rsa2048PlainBase64))
        XCTAssertEqual(rsa.algorithmName, "ssh-rsa")
        XCTAssertFalse(rsa.isModern)
        if case .legacyRSA(_, let bits) = rsa {
            XCTAssertEqual(bits, 2048)
        } else {
            XCTFail("Expected .legacyRSA key")
        }

        // allowLegacyRSASHA1 == false MUST reject with .legacyRSADisabled
        XCTAssertThrowsError(
            try SSHPrivateKeyLoader.load(Self.wrapOpenSSHKey(Self.rsa2048PlainBase64), allowLegacyRSASHA1: false)
        ) { error in
            XCTAssertEqual(error as? SSHPrivateKeyLoadError, .legacyRSADisabled)
            XCTAssertTrue(error.localizedDescription.contains("disabled"), error.localizedDescription)
        }
    }

    // MARK: - Encrypted OpenSSH Keys via Upstream Citadel (Within Limit + Boundary + Wrong Passphrase)

    func testLoadsFixedEncryptedOpenSSHKATsWithinCitadelLimit() throws {
        // AES-256-CTR + 4 bcrypt rounds (Ed25519)
        let edAES256R4 = try SSHPrivateKeyLoader.load(
            Self.wrapOpenSSHKey(Self.ed25519EncryptedAES256R4Base64),
            passphrase: Self.katPassphrase
        )
        if case .ed25519(let key) = edAES256R4 {
            XCTAssertEqual(
                key.publicKey.rawRepresentation.base64EncodedString(),
                Self.ed25519EncryptedAES256R4PublicKeyBase64
            )
        } else {
            XCTFail("Expected .ed25519 key")
        }

        // AES-128-CTR + 4 bcrypt rounds (Ed25519)
        let edAES128R4 = try SSHPrivateKeyLoader.load(
            Self.wrapOpenSSHKey(Self.ed25519EncryptedAES128R4Base64),
            passphrase: Self.katPassphrase
        )
        if case .ed25519(let key) = edAES128R4 {
            XCTAssertEqual(
                key.publicKey.rawRepresentation.base64EncodedString(),
                Self.ed25519EncryptedAES128R4PublicKeyBase64
            )
        } else {
            XCTFail("Expected .ed25519 key")
        }

        // RSA 2048-bit + AES-256-CTR + 16 bcrypt rounds (matches recommendedBcryptRounds!)
        let rsaR16 = try SSHPrivateKeyLoader.load(
            Self.wrapOpenSSHKey(Self.rsa2048EncryptedR16Base64),
            passphrase: Self.katPassphrase
        )
        XCTAssertEqual(rsaR16.algorithmName, "ssh-rsa")
        XCTAssertFalse(rsaR16.isModern)
        if case .legacyRSA(_, let bits) = rsaR16 {
            XCTAssertEqual(bits, 2048)
        } else {
            XCTFail("Expected .legacyRSA key")
        }
    }

    @MainActor
    func testAcceptsExactCitadelMaxBcryptRoundsOffMainActor() async throws {
        let keyText = Self.wrapOpenSSHKey(Self.ed25519EncryptedAES256R31Base64)

        let syncResolved = try SSHPrivateKeyLoader.load(keyText, passphrase: Self.katPassphrase)
        if case .ed25519(let key) = syncResolved {
            XCTAssertEqual(
                key.publicKey.rawRepresentation.base64EncodedString(),
                Self.ed25519EncryptedAES256R31PublicKeyBase64
            )
        } else {
            XCTFail("Expected .ed25519 key")
        }

        let asyncResolved = try await SSHPrivateKeyLoader.loadAsync(keyText, passphrase: Self.katPassphrase)
        if case .ed25519(let key) = asyncResolved {
            XCTAssertEqual(
                key.publicKey.rawRepresentation.base64EncodedString(),
                Self.ed25519EncryptedAES256R31PublicKeyBase64
            )
        } else {
            XCTFail("Expected .ed25519 key")
        }
    }

    func testWrongPassphraseThrowsSpecificIncorrectPassphraseError() {
        let wrong = "wrong-secret-passphrase-never-leak"

        for keyBase64 in [Self.ed25519EncryptedAES256R4Base64, Self.rsa2048EncryptedR16Base64] {
            let pem = Self.wrapOpenSSHKey(keyBase64)
            XCTAssertThrowsError(try SSHPrivateKeyLoader.load(pem, passphrase: wrong)) { error in
                XCTAssertEqual(error as? SSHPrivateKeyLoadError, .incorrectPassphrase)
                XCTAssertFalse(error.localizedDescription.contains(wrong))
                XCTAssertFalse(error.localizedDescription.contains(Self.katPassphrase))
            }

            XCTAssertThrowsError(try SSHPrivateKeyLoader.load(pem, passphrase: "")) { error in
                XCTAssertEqual(error as? SSHPrivateKeyLoadError, .passphraseRequired)
            }
        }
    }

    func testEncryptedOpenSSHECDSAReportsUnsupportedEncryptedKeyType() {
        let pem = Self.wrapOpenSSHKey(Self.ecdsaP256EncryptedR4Base64)
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(pem, passphrase: Self.katPassphrase)) { error in
            XCTAssertEqual(
                error as? SSHPrivateKeyLoadError,
                .unsupportedEncryptedKeyType("ecdsa-sha2-nistp256")
            )
            let message = error.localizedDescription
            XCTAssertTrue(message.contains("unencrypted ECDSA"), message)
            XCTAssertTrue(message.contains("1–\(SSHPrivateKeySupport.maxSupportedBcryptRounds)"), message)
            XCTAssertFalse(message.contains(Self.katPassphrase), message)
        }
    }

    // MARK: - Over-Limit Bcrypt Rounds & Invalid Formats

    func testRejectsOverLimitBcryptRoundsWithActionableHonestError() {
        let maxRounds = SSHPrivateKeySupport.maxSupportedBcryptRounds

        // Real ssh-keygen -a 32 Ed25519 key (exactly maxSupported + 1).
        let r32PEM = Self.wrapOpenSSHKey(Self.ed25519EncryptedAES256R32Base64)
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(r32PEM, passphrase: Self.katPassphrase)) { error in
            XCTAssertEqual(
                error as? SSHPrivateKeyLoadError,
                .unsupportedBcryptRounds(rounds: maxRounds + 1, maxSupported: maxRounds)
            )
            let message = error.localizedDescription
            XCTAssertTrue(message.contains("1–\(maxRounds)"), message)
            XCTAssertTrue(
                message.contains("ssh-keygen -p -a \(SSHPrivateKeySupport.recommendedBcryptRounds)"),
                message
            )
            XCTAssertFalse(message.contains("ssh-keygen -p -a 100"), message)
            XCTAssertFalse(message.contains(Self.katPassphrase), message)
        }

        // Synthetic 100-round and 0-round headers (for both Ed25519 and RSA).
        for (rounds, keyType) in [(UInt32(100), "ssh-rsa"), (UInt32(0), "ssh-ed25519")] {
            let pem = makeSyntheticBcryptHeader(rounds: rounds, publicKeyType: keyType)
            XCTAssertThrowsError(try SSHPrivateKeyLoader.load(pem, passphrase: "secret")) { error in
                XCTAssertEqual(
                    error as? SSHPrivateKeyLoadError,
                    .unsupportedBcryptRounds(rounds: Int(rounds), maxSupported: maxRounds)
                )
                XCTAssertFalse(error.localizedDescription.contains("secret"))
            }
        }
    }

    func testMalformedKeyThrowsInvalidKeyFormatNotIncorrectPassphrase() {
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load("   \n\t ")) { error in
            XCTAssertEqual(error as? SSHPrivateKeyLoadError, .emptyKey)
        }
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load("not-a-private-key", passphrase: "pw")) { error in
            XCTAssertEqual(error as? SSHPrivateKeyLoadError, .invalidKeyFormat)
        }
        let badBase64 = Self.wrapOpenSSHKey("%%%not-valid-base64%%%")
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(badBase64, passphrase: "pw")) { error in
            XCTAssertEqual(error as? SSHPrivateKeyLoadError, .invalidKeyFormat)
        }
        // Truncated encrypted private section (not a multiple of 16-byte AES block size).
        var payload = Data("openssh-key-v1\0".utf8)
        appendSSHString(Data("aes256-ctr".utf8), to: &payload)
        appendSSHString(Data("bcrypt".utf8), to: &payload)
        var kdfOpts = Data()
        appendSSHString(Data(repeating: 0x22, count: 16), to: &kdfOpts)
        appendUInt32(4, to: &kdfOpts)
        appendSSHString(kdfOpts, to: &payload)
        appendUInt32(1, to: &payload)
        var pub = Data()
        appendSSHString(Data("ssh-ed25519".utf8), to: &pub)
        appendSSHString(Data(repeating: 0x33, count: 32), to: &pub)
        appendSSHString(pub, to: &payload)
        appendSSHString(Data(repeating: 0x44, count: 10), to: &payload)
        let truncated = Self.wrapOpenSSHKey(payload.base64EncodedString())
        XCTAssertThrowsError(try SSHPrivateKeyLoader.load(truncated, passphrase: "pw")) { error in
            XCTAssertEqual(error as? SSHPrivateKeyLoadError, .invalidKeyFormat)
        }
    }

    func testLoadAsyncPropagatesCancellationWithoutWrapping() async {
        let keyText = Self.wrapOpenSSHKey(Self.ed25519PlainBase64)
        let cancelledTask = Task { () throws -> SSHResolvedPrivateKey in
            withUnsafeCurrentTask { $0?.cancel() }
            return try await SSHPrivateKeyLoader.loadAsync(keyText)
        }
        do {
            _ = try await cancelledTask.value
            XCTFail("Expected CancellationError")
        } catch is CancellationError {
            // Expected: raw CancellationError is never wrapped.
        } catch {
            XCTFail("Expected raw CancellationError, got \(error)")
        }
    }

    // MARK: - RSA Exact Bit-Length & Weak Key Rejection

    func testExactRSAModulusBitLengthStripsLeadingSignByte() {
        let mod2048 = [UInt8(0x00), UInt8(0x80)] + [UInt8](repeating: 0x01, count: 255)
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: mod2048), 2048)

        let mod2040 = [UInt8(0x00), UInt8(0xFF)] + [UInt8](repeating: 0x01, count: 254)
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: mod2040), 2040)

        let mod2047 = [UInt8(0x7F)] + [UInt8](repeating: 0xFF, count: 255)
        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: mod2047), 2047)

        XCTAssertEqual(SSHPrivateKeyLoader.rsaModulusBitLength(fromMPInt: [0, 0, 0]), 0)
    }

    func testRejectsWeakRSABelow2048BitsWithSpecificWeakRSAKeyError() {
        let weakPEM = Self.wrapOpenSSHKey(Self.rsa1024WeakBase64)
        for allowLegacy in [false, true] {
            XCTAssertThrowsError(try SSHPrivateKeyLoader.load(weakPEM, allowLegacyRSASHA1: allowLegacy)) { error in
                XCTAssertEqual(
                    error as? SSHPrivateKeyLoadError,
                    .weakRSAKey(bits: 1024, minimum: SSHPrivateKeySupport.minimumRSABits)
                )
                XCTAssertTrue(error.localizedDescription.contains("2048"), error.localizedDescription)
            }
        }
    }

    func testSecretBufferWipesBackingMemoryInPlaceWithoutReallocation() {
        let secret = SSHSecretBuffer(utf8: "top-secret-ssh-passphrase-material")
        XCTAssertGreaterThan(secret.count, 0)
        let addressBefore = secret.rawBytes.baseAddress
        XCTAssertTrue(secret.rawBytes.contains(where: { $0 != 0 }))

        secret.wipe()

        XCTAssertEqual(
            secret.rawBytes.baseAddress,
            addressBefore,
            "wipe() must zero the original unmanaged buffer in place without CoW reallocation"
        )
        XCTAssertTrue(
            secret.rawBytes.allSatisfy { $0 == 0 },
            "every byte of wiped SSHSecretBuffer must be 0x00"
        )
    }

    // MARK: - Live In-Process NIOSSH Loopback Server Handshake (Zero XCTSkip)

    func testInProcessNIOSSHLoopbackAuthenticatesEd25519AndECDSAAndRefusesBadHostKey() async throws {
        let serverHostPriv = Curve25519.Signing.PrivateKey()
        let serverHostNIO = NIOSSHPrivateKey(ed25519Key: serverHostPriv)
        let serverHostPubString = String(openSSHPublicKey: serverHostNIO.publicKey)
        let wrongHostPubString = String(openSSHPublicKey: NIOSSHPrivateKey(ed25519Key: Curve25519.Signing.PrivateKey()).publicKey)

        let clientEd = Curve25519.Signing.PrivateKey()
        let clientP256 = P256.Signing.PrivateKey()
        let clientP384 = P384.Signing.PrivateKey()
        let clientP521 = P521.Signing.PrivateKey()

        let authorizedKeys: Set<NIOSSHPublicKey> = [
            NIOSSHPrivateKey(ed25519Key: clientEd).publicKey,
            NIOSSHPrivateKey(p256Key: clientP256).publicKey,
            NIOSSHPrivateKey(p384Key: clientP384).publicKey,
            NIOSSHPrivateKey(p521Key: clientP521).publicKey,
        ]

        let group = MultiThreadedEventLoopGroup(numberOfThreads: 1)
        let bootstrap = ServerBootstrap(group: group)
            .serverChannelOption(ChannelOptions.socketOption(.so_reuseaddr), value: 1)
            .childChannelInitializer { channel in
                let config = SSHServerConfiguration(
                    hostKeys: [serverHostNIO],
                    userAuthDelegate: StaticPublicKeyAuthDelegate(username: "tester", authorizedKeys: authorizedKeys),
                    globalRequestDelegate: nil
                )
                return channel.pipeline.addHandler(NIOSSHHandler(role: .server(config), allocator: channel.allocator, inboundChildChannelInitializer: nil))
            }

        let serverChannel = try await bootstrap.bind(host: "127.0.0.1", port: 0).get()
        let port = try XCTUnwrap(serverChannel.localAddress?.port)

        do {
            let observed = try await SSHConnection.inspectHostKey(host: "127.0.0.1", port: port)
            XCTAssertEqual(observed, serverHostPubString)

            let keyStrings: [String] = [
                makeUnencryptedOpenSSHEd25519(clientEd),
                clientP256.pemRepresentation,
                clientP384.pemRepresentation,
                clientP521.pemRepresentation,
            ]

            for keyText in keyStrings {
                let conn = SSHConnection(
                    host: "127.0.0.1",
                    port: port,
                    username: "tester",
                    privateKey: keyText,
                    trustedHostKey: serverHostPubString,
                    allowLegacyRSASHA1: false
                )
                let client = try await conn.connect(timeout: 5)
                try await client.close()
            }

            let badHostConn = SSHConnection(
                host: "127.0.0.1",
                port: port,
                username: "tester",
                privateKey: clientP256.pemRepresentation,
                trustedHostKey: wrongHostPubString,
                allowLegacyRSASHA1: false
            )
            do {
                let client = try await badHostConn.connect(timeout: 5)
                try? await client.close()
                XCTFail("Connection with mismatched trustedHostKey should have failed")
            } catch {
                // Expected refusal.
            }
        } catch {
            try? await serverChannel.close().get()
            try? await group.shutdownGracefully()
            throw error
        }
        try? await serverChannel.close().get()
        try? await group.shutdownGracefully()
    }

    // MARK: - Helpers

    private func makeUnencryptedOpenSSHEd25519(_ key: Curve25519.Signing.PrivateKey) -> String {
        var payload = Data("openssh-key-v1\0".utf8)
        appendSSHString(Data("none".utf8), to: &payload)
        appendSSHString(Data("none".utf8), to: &payload)
        appendSSHString(Data(), to: &payload)
        appendUInt32(1, to: &payload)

        var pubBlob = Data()
        appendSSHString(Data("ssh-ed25519".utf8), to: &pubBlob)
        appendSSHString(key.publicKey.rawRepresentation, to: &pubBlob)
        appendSSHString(pubBlob, to: &payload)

        var priv = Data()
        appendUInt32(0x11223344, to: &priv)
        appendUInt32(0x11223344, to: &priv)
        appendSSHString(Data("ssh-ed25519".utf8), to: &priv)
        appendSSHString(key.publicKey.rawRepresentation, to: &priv)
        appendSSHString(key.rawRepresentation + key.publicKey.rawRepresentation, to: &priv)
        appendSSHString(Data("test".utf8), to: &priv)
        let padLen = (8 - (priv.count % 8)) % 8
        for i in 0..<padLen {
            priv.append(UInt8(i + 1))
        }
        appendSSHString(priv, to: &payload)
        return Self.wrapOpenSSHKey(payload.base64EncodedString())
    }

    private func makeSyntheticBcryptHeader(rounds: UInt32, publicKeyType: String) -> String {
        var payload = Data("openssh-key-v1\0".utf8)
        appendSSHString(Data("aes256-ctr".utf8), to: &payload)
        appendSSHString(Data("bcrypt".utf8), to: &payload)
        var kdfOpts = Data()
        appendSSHString(Data(repeating: 0x11, count: 16), to: &kdfOpts)
        appendUInt32(rounds, to: &kdfOpts)
        appendSSHString(kdfOpts, to: &payload)
        appendUInt32(1, to: &payload)
        var pub = Data()
        appendSSHString(Data(publicKeyType.utf8), to: &pub)
        appendSSHString(pub, to: &payload)
        appendSSHString(Data(repeating: 0, count: 32), to: &payload)
        return Self.wrapOpenSSHKey(payload.base64EncodedString())
    }

    private func appendUInt32(_ value: UInt32, to data: inout Data) {
        var be = value.bigEndian
        withUnsafeBytes(of: &be) { data.append(contentsOf: $0) }
    }

    private func appendSSHString(_ value: Data, to data: inout Data) {
        appendUInt32(UInt32(value.count), to: &data)
        data.append(value)
    }
}

private final class StaticPublicKeyAuthDelegate: NIOSSHServerUserAuthenticationDelegate {
    let supportedAuthenticationMethods: NIOSSHAvailableUserAuthenticationMethods = [.publicKey]
    private let username: String
    private let authorizedKeys: Set<NIOSSHPublicKey>

    init(username: String, authorizedKeys: Set<NIOSSHPublicKey>) {
        self.username = username
        self.authorizedKeys = authorizedKeys
    }

    func requestReceived(
        request: NIOSSHUserAuthenticationRequest,
        responsePromise: EventLoopPromise<NIOSSHUserAuthenticationOutcome>
    ) {
        guard request.username == username,
              case .publicKey(let offer) = request.request,
              authorizedKeys.contains(offer.publicKey) else {
            responsePromise.succeed(.failure)
            return
        }
        responsePromise.succeed(.success)
    }
}
