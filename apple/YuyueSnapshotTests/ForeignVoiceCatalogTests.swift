import Foundation
import Testing
import YuyueCore
@testable import Yuyue

@MainActor
struct ForeignVoiceCatalogTests {
    private static func sampleVoices() -> [any Voice] {
        let pokkaDaniel = PokkaVoice(spec: PokkaVoiceSpec(
            id: "pokka.en-gb-m",
            voiceKey: "en_gb_m",
            name: "Daniel",
            lang: "en",
            variety: "en-GB",
            gender: .m,
            narrator: true,
            mini: true,
            summary: "沉稳英音男声"
        ))
        let pokkaMaya = PokkaVoice(spec: PokkaVoiceSpec(
            id: "pokka.en-us-f",
            voiceKey: "en_us_f",
            name: "Maya",
            lang: "en",
            variety: "en-US",
            gender: .f,
            narrator: false,
            mini: true,
            summary: "清亮美音女声"
        ))
        let neuttsAmelia = NeuTtsVoice(spec: NeuTtsVoiceSpec(
            id: "neutts.amelia",
            voiceKey: "amelia",
            name: "Amelia",
            lang: "en",
            gender: .f,
            narrator: true,
            summary: "柔和英式旁白",
            transcript: "hello"
        ))
        let kokoroGeorge = KokoroVoice(speaker: KokoroSpeaker(
            id: "kokoro.bm_george",
            voiceId: "bm_george",
            sid: 1,
            name: "George",
            lang: "en",
            gender: .m,
            narrator: true,
            summary: "醇厚英伦男声"
        ))
        let edgeSonia = CloudVoice(
            provider: .edge,
            voiceID: "en-GB-SoniaNeural",
            name: "Sonia",
            language: "en-GB",
            gender: "female"
        )
        let openaiOnyx = CloudVoice(
            provider: .openai,
            voiceID: "onyx",
            name: "Onyx",
            language: nil,
            gender: "male"
        )
        return [openaiOnyx, kokoroGeorge, edgeSonia, pokkaDaniel, neuttsAmelia, pokkaMaya]
    }

    @Test func groupsVoicesInCanonicalCategoryOrder() {
        let sections = ForeignVoiceCatalog.sections(from: Self.sampleVoices())
        let categories = sections.map(\.category)
        #expect(categories == [.pokka, .neutts, .kokoro, .cloud(.edge), .cloud(.openai)])
        #expect(sections[0].items.map(\.name) == ["Daniel", "Maya"])
        #expect(sections[0].items[0].badge == "en-GB")
        #expect(sections[0].items[0].gender == .m)
        #expect(ForeignVoiceCatalog.hasGenderMetadata(in: sections))
        #expect(ForeignVoiceCatalog.category(of: "pokka.en-gb-m", in: sections) == .pokka)
        #expect(ForeignVoiceCatalog.category(of: "", in: sections) == nil)
        #expect(ForeignVoiceCatalog.category(of: ForeignPrefs.systemVoiceSentinel, in: sections) == nil)
    }

    @Test func filtersBySearchTokensCategoryAndGender() {
        let sections = ForeignVoiceCatalog.sections(from: Self.sampleVoices())

        // Multi-token search across name, accent keyword, and source alias
        let ukPokka = ForeignVoiceCatalog.filter(sections: sections, query: "pokka 英音", category: nil, gender: .all)
        #expect(ukPokka.count == 1)
        #expect(ukPokka[0].items.map(\.id) == ["pokka.en-gb-m"])

        // Search by provider alias + gender keyword
        let edgeFemale = ForeignVoiceCatalog.filter(sections: sections, query: "微软 女声", category: nil, gender: .all)
        #expect(edgeFemale.count == 1)
        #expect(edgeFemale[0].items.map(\.id) == ["cloud.edge.en-GB-SoniaNeural"])

        // Gender filter combined with category filter
        let pokkaFemale = ForeignVoiceCatalog.filter(sections: sections, query: "", category: .pokka, gender: .female)
        #expect(pokkaFemale.count == 1)
        #expect(pokkaFemale[0].items.map(\.name) == ["Maya"])

        let maleAll = ForeignVoiceCatalog.filter(sections: sections, query: "", category: nil, gender: .male)
        #expect(maleAll.flatMap(\.items).map(\.name) == ["Daniel", "George", "Onyx"])

        // Unmatched search returns empty
        let empty = ForeignVoiceCatalog.filter(sections: sections, query: "不存在的声音xyz", category: nil, gender: .all)
        #expect(empty.isEmpty)
    }

    @Test func matchesQuickOptionsWithMultiTokenQuery() {
        #expect(ForeignVoiceCatalog.matchesQuickOption(
            title: "跟随朗读设置",
            detail: "当前跟随：Daniel · Pokka 离线",
            keywords: "follow reading 推荐",
            query: ""
        ))
        #expect(ForeignVoiceCatalog.matchesQuickOption(
            title: "跟随朗读设置",
            detail: "当前跟随：Daniel · Pokka 离线",
            keywords: "follow reading 推荐",
            query: "跟随 daniel"
        ))
        #expect(ForeignVoiceCatalog.matchesQuickOption(
            title: "系统自带语音",
            detail: "始终使用本机系统语音朗读单词",
            keywords: "system en-gb 英音",
            query: "系统 英音"
        ))
        #expect(!ForeignVoiceCatalog.matchesQuickOption(
            title: "系统自带语音",
            detail: "始终使用本机系统语音朗读单词",
            keywords: "system en-gb 英音",
            query: "kokoro"
        ))
    }
}
