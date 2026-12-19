import XCTest
@testable import PocketNode

/// Spanish, Russian and Simplified Chinese in both catalogs: every English
/// key has a `translated`, non-empty unit in each language (a missing unit, or
/// one left `new`, would show English or nothing), each plural carries the
/// language's CLDR categories, and every format specifier matches the
/// English argument for argument, in the same order and of the same type. A
/// translation that reorders its arguments for grammar is listed in
/// `reordered`; any other reordering is a swapped argument.
final class StringCatalogTranslationTests: XCTestCase {

    static let languages = ["es", "ru", "zh-Hans"]

    static let pluralCategories: [String: Set<String>] = [
        "es": ["one", "many", "other"],
        "ru": ["one", "few", "many", "other"],
        "zh-Hans": ["other"],
    ]

    /// Translations whose arguments appear in a different order than the
    /// English, on purpose (the positional indices still name the same
    /// arguments).
    static let reordered: Set<String> = [
        "es:wallets.found_accounts",
        "ru:wallets.found_accounts",
        "zh-Hans:wallets.found_accounts",
        "zh-Hans:send.address.wrong_network",
        "zh-Hans:wallets.remove_dao",
    ]

    static let catalogs = ["Resources/Localizable.xcstrings", "Resources/InfoPlist.xcstrings"]

    static func strings(_ catalog: String) throws -> [String: [String: Any]] {
        let data = try Data(contentsOf: SourceFiles.app(catalog))
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        return try XCTUnwrap(json["strings"] as? [String: [String: Any]])
    }

    typealias Subs = [String: (arg: Int, type: String)]

    static func value(_ unit: Any?) -> (state: String?, value: String?) {
        let stringUnit = (unit as? [String: Any])?["stringUnit"] as? [String: Any]
        return (stringUnit?["state"] as? String, stringUnit?["value"] as? String)
    }

    static func plural(_ node: [String: Any]?) -> [String: [String: Any]]? {
        (node?["variations"] as? [String: Any])?["plural"] as? [String: [String: Any]]
    }

    static func substitutions(_ node: [String: Any]?) -> [String: [String: Any]] {
        node?["substitutions"] as? [String: [String: Any]] ?? [String: [String: Any]]()
    }

    static func subs(_ node: [String: Any]?) -> Subs {
        substitutions(node).mapValues { (($0["argNum"] as? Int) ?? 0, ($0["formatSpecifier"] as? String) ?? "") }
    }

    /// Every problem with `language`'s unit for one key, as readable lines.
    static func problems(key: String, english en: [String: Any], translation tr: [String: Any]?, language: String) -> [String] {
        let id = "\(language) \(key)"
        guard let tr else { return ["\(id): no translation"] }
        var out: [String] = []
        let categories = pluralCategories[language]!
        func checkUnit(_ unit: Any?, _ form: String, english: String?, subs: Subs = [:], enSubs: Subs = [:]) {
            let (state, value) = Self.value(unit)
            guard state == "translated" else { out.append("\(id) \(form): state \(state ?? "missing")"); return }
            guard let value, !value.trimmingCharacters(in: .whitespaces).isEmpty else { out.append("\(id) \(form): empty"); return }
            if value.contains("\u{2014}") { out.append("\(id) \(form): em dash") }
            guard let english else { return }
            let got = StringCatalogFormatTests.arguments(in: value, substitutions: subs)
            let want = StringCatalogFormatTests.arguments(in: english, substitutions: enSubs)
            if got == want { return }
            let sameSet = got.map(\.description).sorted() == want.map(\.description).sorted()
            if !(sameSet && reordered.contains("\(language):\(key)")) {
                out.append("\(id) \(form): arguments \(got) where English has \(want) in \(value.debugDescription)")
            }
        }
        func checkPlural(_ forms: [String: [String: Any]]?, _ form: String, englishOther: String?, isSubstitution: Bool) {
            guard let forms else { out.append("\(id) \(form): no plural variations"); return }
            let missing = categories.subtracting(forms.keys)
            if !missing.isEmpty { out.append("\(id) \(form): plural categories missing \(missing.sorted())") }
            for (category, unit) in forms {
                if isSubstitution {
                    let (state, value) = Self.value(unit)
                    if state != "translated" || (value ?? "").isEmpty { out.append("\(id) \(form).\(category): state \(state ?? "missing")"); continue }
                    if value!.components(separatedBy: "%arg").count != 2 { out.append("\(id) \(form).\(category): needs one %arg in \(value!.debugDescription)") }
                    if value!.contains("\u{2014}") { out.append("\(id) \(form).\(category): em dash") }
                } else {
                    checkUnit(unit, "\(form).\(category)", english: englishOther)
                }
            }
        }
        if let enPlural = plural(en) {
            checkPlural(plural(tr), "plural", englishOther: value(enPlural["other"]).value, isSubstitution: false)
            return out
        }
        let enSubs = subs(en)
        let trSubs = subs(tr)
        for name in substitutions(en).keys.sorted() {
            guard let trSub = substitutions(tr)[name] else { out.append("\(id): substitution \(name) missing"); continue }
            if trSubs[name]?.arg != enSubs[name]?.arg || trSubs[name]?.type != enSubs[name]?.type {
                out.append("\(id): substitution \(name) argument differs from English")
            }
            checkPlural(plural(trSub), "substitution \(name)", englishOther: nil, isSubstitution: true)
        }
        checkUnit(tr, "value", english: value(en).value, subs: trSubs, enSubs: enSubs)
        return out
    }

    static func allProblems() throws -> (problems: [String], checked: Int) {
        var problems: [String] = []
        var checked = 0
        for catalog in catalogs {
            for (key, body) in try strings(catalog) {
                if body["shouldTranslate"] as? Bool == false { continue }
                let locs = body["localizations"] as? [String: [String: Any]] ?? [String: [String: Any]]()
                guard let en = locs["en"] else { continue }
                for language in languages {
                    checked += 1
                    problems += Self.problems(key: key, english: en, translation: locs[language], language: language)
                }
            }
        }
        return (problems, checked)
    }

    func testEveryKeyIsTranslatedInEachLanguageWithMatchingSpecifiers() throws {
        let result = try Self.allProblems()
        XCTAssertGreaterThan(result.checked, 3 * 700)
        XCTAssertEqual(result.problems, [], result.problems.prefix(40).joined(separator: "\n"))
    }

    func testTheReorderedListHoldsOnlyRealReorderings() throws {
        let strings = try Self.strings(Self.catalogs[0])
        for entry in Self.reordered {
            let parts = entry.split(separator: ":", maxSplits: 1).map(String.init)
            let locs = try XCTUnwrap(strings[parts[1]]?["localizations"] as? [String: [String: Any]], entry)
            let en = try XCTUnwrap(locs["en"]), tr = try XCTUnwrap(locs[parts[0]])
            let got = StringCatalogFormatTests.arguments(in: Self.value(tr).value ?? "", substitutions: Self.subs(tr))
            let want = StringCatalogFormatTests.arguments(in: Self.value(en).value ?? "", substitutions: Self.subs(en))
            XCTAssertNotEqual(got, want, "\(entry) is no longer reordered; drop it from the list")
        }
    }

    /// XcodeGen derives the project's regions from the catalogs.
    func testTheProjectKnowsEachRegion() throws {
        let pbxproj = SourceFiles.appRoot.deletingLastPathComponent()
            .appendingPathComponent("PocketNode.xcodeproj/project.pbxproj")
        let text = try String(contentsOf: pbxproj, encoding: .utf8)
        let regions = try XCTUnwrap(text.range(of: #"knownRegions = \([^)]*\)"#, options: .regularExpression).map { String(text[$0]) })
        for language in ["en", "es", "ru", "\"zh-Hans\""] {
            XCTAssertTrue(regions.contains(language), "knownRegions lacks \(language): \(regions)")
        }
    }

    // MARK: - The built app

    static func bundle(_ language: String) throws -> Bundle {
        let path = try XCTUnwrap(Bundle.main.path(forResource: language, ofType: "lproj"), "\(language).lproj is not in the app")
        return try XCTUnwrap(Bundle(path: path))
    }

    static func text(_ key: String, _ language: String, table: String? = nil) throws -> String {
        try bundle(language).localizedString(forKey: key, value: "MISSING", table: table)
    }

    static func format(_ key: String, _ language: String, _ args: CVarArg...) throws -> String {
        String(format: try text(key, language), locale: Locale(identifier: language), arguments: args)
    }

    func testTheAppShipsEachLanguage() throws {
        for language in ["en"] + Self.languages {
            let bundle = try Self.bundle(language)
            XCTAssertNotNil(bundle.path(forResource: "Localizable", ofType: "strings"), "\(language) Localizable.strings")
            XCTAssertNotNil(bundle.path(forResource: "InfoPlist", ofType: "strings"), "\(language) InfoPlist.strings")
        }
    }

    func testSpanishReadsAsSpanish() throws {
        XCTAssertEqual(try Self.text("common.cancel", "es"), "Cancelar")
        XCTAssertEqual(try Self.text("auth.forgot_pin_confirm_message_one_not_backed_up", "es"),
                       "Esto no se puede deshacer. Esta billetera no se ha respaldado.")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "es", 1), "Queda 1 intento")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "es", 3), "Quedan 3 intentos")
        XCTAssertEqual(try Self.format("dao.error.withdraw_fee_insufficient_amounts", "es", "1.5", "0.001"),
                       "No hay suficientes CKB fuera de tus depósitos para pagar la comisión de red. Tienes 1.5 CKB disponibles; la comisión es de 0.001 CKB.")
        XCTAssertEqual(try Self.format("dao.estimated_reward", "es", 30, "2"), "30 días: aprox. +2 CKB")
        XCTAssertEqual(try Self.text("NSCameraUsageDescription", "es", table: "InfoPlist"),
                       "Pocket Node usa la cámara para escanear direcciones CKB.")
    }

    func testRussianReadsAsRussianWithItsPluralForms() throws {
        XCTAssertEqual(try Self.text("common.cancel", "ru"), "Отмена")
        XCTAssertEqual(try Self.text("auth.forgot_pin_confirm_message_one_not_backed_up", "ru"),
                       "Это действие нельзя отменить. Для этого кошелька не создана резервная копия.")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "ru", 1), "Осталась 1 попытка")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "ru", 3), "Осталось 3 попытки")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "ru", 5), "Осталось 5 попыток")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "ru", 21), "Осталась 21 попытка")
        XCTAssertEqual(try Self.format("dao.error.withdraw_fee_insufficient_amounts", "ru", "1.5", "0.001"),
                       "Недостаточно CKB вне ваших депозитов для оплаты сетевой комиссии. Доступно: 1.5 CKB; комиссия: 0.001 CKB.")
        XCTAssertEqual(try Self.format("dao.estimated_reward", "ru", 2, "2"), "2 дня: около +2 CKB")
        XCTAssertEqual(try Self.text("NSCameraUsageDescription", "ru", table: "InfoPlist"),
                       "Pocket Node использует камеру для сканирования адресов CKB.")
    }

    func testSimplifiedChineseReadsAsSimplifiedChinese() throws {
        XCTAssertEqual(try Self.text("common.cancel", "zh-Hans"), "取消")
        XCTAssertEqual(try Self.text("auth.forgot_pin_confirm_message_one_not_backed_up", "zh-Hans"), "此操作无法撤销。此钱包尚未备份。")
        XCTAssertEqual(try Self.format("auth.attempts_remaining", "zh-Hans", 3), "还剩 3 次尝试机会")
        XCTAssertEqual(try Self.format("dao.error.withdraw_fee_insufficient_amounts", "zh-Hans", "1.5", "0.001"),
                       "存款之外的 CKB 不足以支付网络手续费。您可用 1.5 CKB；手续费为 0.001 CKB。")
        XCTAssertEqual(try Self.format("dao.estimated_reward", "zh-Hans", 30, "2"), "30 天：约 +2 CKB")
        XCTAssertEqual(try Self.text("NSCameraUsageDescription", "zh-Hans", table: "InfoPlist"), "Pocket Node 使用相机扫描 CKB 地址。")
    }

    // MARK: - Negative controls

    func testTheChecksCatchBrokenUnits() {
        let en: [String: Any] = ["stringUnit": ["state": "translated", "value": "From %1$@ to %2$@"]]
        func unit(_ value: String, state: String = "translated") -> [String: Any] { ["stringUnit": ["state": state, "value": value]] }
        XCTAssertEqual(Self.problems(key: "k", english: en, translation: unit("De %1$@ a %2$@"), language: "es"), [])
        XCTAssertEqual(Self.problems(key: "k", english: en, translation: unit("De %2$@ a %1$@"), language: "es").count, 1)
        XCTAssertEqual(Self.problems(key: "k", english: en, translation: unit("De %1$@ a %2$lld"), language: "es").count, 1)
        XCTAssertEqual(Self.problems(key: "k", english: en, translation: unit("De %1$@ a %2$@", state: "new"), language: "es").count, 1)
        XCTAssertEqual(Self.problems(key: "k", english: en, translation: nil, language: "ru").count, 1)
        let enPlural: [String: Any] = ["variations": ["plural": ["one": unit("%lld day"), "other": unit("%lld days")]]]
        let ruShort: [String: Any] = ["variations": ["plural": ["one": unit("%lld день"), "other": unit("%lld дня")]]]
        XCTAssertEqual(Self.problems(key: "k", english: enPlural, translation: ruShort, language: "ru"),
                       ["ru k plural: plural categories missing [\"few\", \"many\"]"])
    }
}
