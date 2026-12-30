package app.yuyue.reader

import app.yuyue.speech.BookVoice
import app.yuyue.speech.CloudVoice
import app.yuyue.speech.KokoroVoice
import app.yuyue.speech.NeuTtsVoice
import app.yuyue.speech.PokkaVoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.yuyue_core.CharacterGender
import uniffi.yuyue_core.KokoroSpeaker
import uniffi.yuyue_core.NeuTtsVoiceSpec
import uniffi.yuyue_core.PokkaVoiceSpec

class VoicePickerCatalogTest {
    private fun sampleVoices(): List<BookVoice> = listOf(
        CloudVoice(
            provider = CloudVoice.Provider.OpenAI,
            voiceID = "onyx",
            name = "Onyx",
            language = null,
            gender = "male",
        ),
        KokoroVoice(
            KokoroSpeaker(
                id = "kokoro.bm_george",
                voiceId = "bm_george",
                sid = 1u,
                name = "George",
                lang = "en",
                gender = CharacterGender.M,
                narrator = true,
                summary = "醇厚英伦男声",
            ),
        ),
        CloudVoice(
            provider = CloudVoice.Provider.Edge,
            voiceID = "en-GB-SoniaNeural",
            name = "Sonia",
            language = "en-GB",
            gender = "female",
        ),
        PokkaVoice(
            PokkaVoiceSpec(
                id = "pokka.en-gb-m",
                voiceKey = "en_gb_m",
                name = "Daniel",
                lang = "en",
                variety = "en-GB",
                gender = CharacterGender.M,
                narrator = true,
                mini = true,
                summary = "沉稳英音男声",
            ),
        ),
        NeuTtsVoice(
            NeuTtsVoiceSpec(
                id = "neutts.amelia",
                voiceKey = "amelia",
                name = "Amelia",
                lang = "en",
                gender = CharacterGender.F,
                narrator = true,
                summary = "柔和英式旁白",
                transcript = "hello",
            ),
        ),
        PokkaVoice(
            PokkaVoiceSpec(
                id = "pokka.en-us-f",
                voiceKey = "en_us_f",
                name = "Maya",
                lang = "en",
                variety = "en-US",
                gender = CharacterGender.F,
                narrator = false,
                mini = true,
                summary = "清亮美音女声",
            ),
        ),
    )

    @Test
    fun groupsVoicesInCanonicalPerSourceCategoryOrder() {
        val sections = VoicePickerCatalog.sections(sampleVoices())
        assertEquals(
            listOf(
                VoicePickerCategory.Pokka,
                VoicePickerCategory.NeuTts,
                VoicePickerCategory.Kokoro,
                VoicePickerCategory.Cloud(CloudVoice.Provider.Edge),
                VoicePickerCategory.Cloud(CloudVoice.Provider.OpenAI),
            ),
            sections.map { it.category },
        )
        assertEquals(listOf("Daniel", "Maya"), sections[0].items.map { it.name })
        assertEquals("en-GB", sections[0].items[0].badge)
    }

    @Test
    fun filtersByQueryCategoryAndGender() {
        val sections = VoicePickerCatalog.sections(sampleVoices())

        val ukPokka = VoicePickerCatalog.filter(sections, "pokka 英音", null, VoicePickerGenderFilter.ALL)
        assertEquals(1, ukPokka.size)
        assertEquals(listOf("pokka.en-gb-m"), ukPokka[0].items.map { it.id })

        val edgeFemale = VoicePickerCatalog.filter(sections, "微软 女声", null, VoicePickerGenderFilter.ALL)
        assertEquals(1, edgeFemale.size)
        assertEquals(listOf("cloud.edge.en-GB-SoniaNeural"), edgeFemale[0].items.map { it.id })

        val pokkaFemale = VoicePickerCatalog.filter(
            sections,
            "",
            VoicePickerCategory.Pokka,
            VoicePickerGenderFilter.FEMALE,
        )
        assertEquals(listOf("Maya"), pokkaFemale.flatMap { it.items }.map { it.name })

        val maleAll = VoicePickerCatalog.filter(sections, "", null, VoicePickerGenderFilter.MALE)
        assertEquals(listOf("Daniel", "George", "Onyx"), maleAll.flatMap { it.items }.map { it.name })

        val none = VoicePickerCatalog.filter(sections, "不存在的声音xyz", null, VoicePickerGenderFilter.ALL)
        assertTrue(none.isEmpty())
    }

    @Test
    fun matchesQuickOptionsWithMultiTokenQuery() {
        assertTrue(
            VoicePickerCatalog.matchesQuickOption(
                title = "跟随朗读设置",
                detail = "当前跟随：Daniel",
                keywords = "follow reading 推荐",
                query = "跟随 daniel",
            ),
        )
        assertTrue(
            VoicePickerCatalog.matchesQuickOption(
                title = "系统自带语音",
                detail = "英音 (en-GB)",
                keywords = "system en-gb 英音",
                query = "系统 英音",
            ),
        )
        assertFalse(
            VoicePickerCatalog.matchesQuickOption(
                title = "系统自带语音",
                detail = "英音 (en-GB)",
                keywords = "system en-gb 英音",
                query = "kokoro",
            ),
        )
    }
}
