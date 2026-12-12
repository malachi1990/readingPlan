package org.bible.reading.tts

import java.net.URLEncoder

enum class TtsEngineType(
    val id: String,
    val displayName: String,
    val description: String
) {
    PIPER(
        id = "piper",
        displayName = "Piper TTS (Neural)",
        description = "High-quality, fast local neural text-to-speech. Self-contained and requires no background services."
    ),
    KOKORO(
        id = "kokoro",
        displayName = "Kokoro-82M TTS",
        description = "Modern 82M open-weight text-to-speech model known for expressive and human-like natural delivery."
    ),
    SYSTEM(
        id = "system",
        displayName = "System Speech (Fallback)",
        description = "Built-in operating system speech engine (e.g., espeak-ng on Linux, say on macOS, SAPI on Windows)."
    )
}

data class TtsVoice(
    val id: String,
    val name: String,
    val displayName: String,
    val language: String,
    val gender: String,
    val engineType: TtsEngineType,
    val quality: String = "medium",
    val modelFileName: String = "",
    val configFileName: String = "",
    val downloadUrl: String = "",
    val configDownloadUrl: String = "",
    val description: String = "",
    val sizeMb: Double = 60.0
)

object TtsVoiceCatalog {
    // Keep Piper models pinned to v1.0.0 so configs stay single-codepoint compatible with Piper 2023.11.14-2.
    const val DEFAULT_PIPER_V1_BASE_URL = "https://huggingface.co/rhasspy/piper-voices/resolve/v1.0.0"

    private fun encodeUrlSegment(segment: String): String =
        if (segment.all { it.code in 0x20..0x7E && it != ' ' }) {
            segment
        } else {
            URLEncoder.encode(segment, Charsets.UTF_8.name()).replace("+", "%20")
        }

    private fun piperVoice(
        id: String,
        name: String,
        displayName: String,
        language: String,
        gender: String,
        quality: String,
        rawName: String,
        description: String,
        sizeMb: Double
    ): TtsVoice {
        val piperLang = language.replace('-', '_')
        val langFamily = piperLang.substringBefore('_')
        val modelFileName = "$id.onnx"
        val configFileName = "$id.onnx.json"
        val urlPath = "$langFamily/$piperLang/${encodeUrlSegment(rawName)}/$quality/${encodeUrlSegment(modelFileName)}"
        return TtsVoice(
            id = id,
            name = name,
            displayName = displayName,
            language = language,
            gender = gender,
            engineType = TtsEngineType.PIPER,
            quality = quality,
            modelFileName = modelFileName,
            configFileName = configFileName,
            downloadUrl = "$DEFAULT_PIPER_V1_BASE_URL/$urlPath",
            configDownloadUrl = "$DEFAULT_PIPER_V1_BASE_URL/$urlPath.json",
            description = description,
            sizeMb = sizeMb
        )
    }

    private fun kokoroVoice(
        id: String,
        name: String,
        displayName: String,
        language: String,
        gender: String,
        description: String
    ): TtsVoice {
        return TtsVoice(
            id = id,
            name = name,
            displayName = displayName,
            language = language,
            gender = gender,
            engineType = TtsEngineType.KOKORO,
            quality = "high",
            modelFileName = "kokoro.onnx",
            description = description,
            sizeMb = 86.0
        )
    }

    val PIPER_VOICES = listOf(
        piperVoice("en_US-lessac-medium", "Lessac (US)", "Lessac • US English (Natural Narrator)", "en-US", "Neutral/Female", "medium", "lessac", "Clear, articulate, and calm narration. Highly recommended for scripture and commentary.", 60.3),
        piperVoice("en_US-amy-medium", "Amy (US)", "Amy • US English (Warm Female)", "en-US", "Female", "medium", "amy", "Natural, pleasant, and expressive female voice.", 60.3),
        piperVoice("en_US-ryan-medium", "Ryan (US)", "Ryan • US English (Clear Male)", "en-US", "Male", "medium", "ryan", "Confident and articulate male narrator voice.", 60.3),
        piperVoice("en_GB-alan-medium", "Alan (UK)", "Alan • British English (Classic Male)", "en-GB", "Male", "medium", "alan", "Distinguished British English male voice suitable for historical and theological works.", 60.3),
        piperVoice("en_US-bryce-medium", "Bryce (US)", "Bryce • US English (Narrator Male)", "en-US", "Male", "medium", "bryce", "Warm storytelling male voice.", 60.6),
        piperVoice("en_US-lessac-low", "Lessac Low (US)", "Lessac Low • US English (Lightweight)", "en-US", "Neutral/Female", "low", "lessac", "Fast, lightweight model with smaller download footprint.", 60.3),
        piperVoice("en_GB-alan-low", "Alan Low (UK)", "Alan • British English (Low)", "en-GB", "Male", "low", "alan", "Piper low quality British English voice (en_GB-alan-low).", 60.2),
        piperVoice("en_GB-alba-medium", "Alba (UK)", "Alba • British English (Medium)", "en-GB", "Female", "medium", "alba", "Piper medium quality British English voice (en_GB-alba-medium).", 60.3),
        piperVoice("en_GB-aru-medium", "ARU (UK)", "ARU • British English (Medium • 12 speakers)", "en-GB", "Multi-speaker", "medium", "aru", "Piper medium quality British English multi-speaker model (12 speakers; uses default speaker).", 73.2),
        piperVoice("en_GB-cori-high", "Cori High (UK)", "Cori • British English (High)", "en-GB", "Female", "high", "cori", "Piper high quality British English voice (en_GB-cori-high).", 108.9),
        piperVoice("en_GB-cori-medium", "Cori (UK)", "Cori • British English (Medium)", "en-GB", "Female", "medium", "cori", "Piper medium quality British English voice (en_GB-cori-medium).", 60.6),
        piperVoice("en_GB-jenny_dioco-medium", "Jenny (Dioco) (UK)", "Jenny (Dioco) • British English (Medium)", "en-GB", "Female", "medium", "jenny_dioco", "Piper medium quality British English voice (en_GB-jenny_dioco-medium).", 60.3),
        piperVoice("en_GB-northern_english_male-medium", "Northern English Male (UK)", "Northern English Male • British English (Medium)", "en-GB", "Male", "medium", "northern_english_male", "Piper medium quality British English voice (en_GB-northern_english_male-medium).", 60.3),
        piperVoice("en_GB-semaine-medium", "Semaine (UK)", "Semaine • British English (Medium • 4 speakers)", "en-GB", "Multi-speaker", "medium", "semaine", "Piper medium quality British English multi-speaker model (4 speakers; uses default speaker).", 73.2),
        piperVoice("en_GB-southern_english_female-low", "Southern English Female Low (UK)", "Southern English Female • British English (Low)", "en-GB", "Female", "low", "southern_english_female", "Piper low quality British English voice (en_GB-southern_english_female-low).", 60.2),
        piperVoice("en_GB-vctk-medium", "VCTK (UK)", "VCTK • British English (Medium • 109 speakers)", "en-GB", "Multi-speaker", "medium", "vctk", "Piper medium quality British English multi-speaker model (109 speakers; uses default speaker).", 73.4),
        piperVoice("en_US-amy-low", "Amy Low (US)", "Amy • US English (Low)", "en-US", "Female", "low", "amy", "Piper low quality US English voice (en_US-amy-low).", 60.2),
        piperVoice("en_US-arctic-medium", "Arctic (US)", "Arctic • US English (Medium • 18 speakers)", "en-US", "Multi-speaker", "medium", "arctic", "Piper medium quality US English multi-speaker model (18 speakers; uses default speaker).", 73.2),
        piperVoice("en_US-danny-low", "Danny Low (US)", "Danny • US English (Low)", "en-US", "Male", "low", "danny", "Piper low quality US English voice (en_US-danny-low).", 60.2),
        piperVoice("en_US-hfc_female-medium", "HFC Female (US)", "HFC Female • US English (Medium)", "en-US", "Female", "medium", "hfc_female", "Piper medium quality US English voice (en_US-hfc_female-medium).", 60.3),
        piperVoice("en_US-hfc_male-medium", "HFC Male (US)", "HFC Male • US English (Medium)", "en-US", "Male", "medium", "hfc_male", "Piper medium quality US English voice (en_US-hfc_male-medium).", 60.3),
        piperVoice("en_US-joe-medium", "Joe (US)", "Joe • US English (Medium)", "en-US", "Male", "medium", "joe", "Piper medium quality US English voice (en_US-joe-medium).", 60.3),
        piperVoice("en_US-john-medium", "John (US)", "John • US English (Medium)", "en-US", "Male", "medium", "john", "Piper medium quality US English voice (en_US-john-medium).", 60.6),
        piperVoice("en_US-kathleen-low", "Kathleen Low (US)", "Kathleen • US English (Low)", "en-US", "Female", "low", "kathleen", "Piper low quality US English voice (en_US-kathleen-low).", 60.2),
        piperVoice("en_US-kristin-medium", "Kristin (US)", "Kristin • US English (Medium)", "en-US", "Female", "medium", "kristin", "Piper medium quality US English voice (en_US-kristin-medium).", 60.6),
        piperVoice("en_US-kusal-medium", "Kusal (US)", "Kusal • US English (Medium)", "en-US", "Male", "medium", "kusal", "Piper medium quality US English voice (en_US-kusal-medium).", 60.3),
        piperVoice("en_US-l2arctic-medium", "L2-Arctic (US)", "L2-Arctic • US English (Medium • 24 speakers)", "en-US", "Multi-speaker", "medium", "l2arctic", "Piper medium quality US English multi-speaker model (24 speakers; uses default speaker).", 73.2),
        piperVoice("en_US-lessac-high", "Lessac High (US)", "Lessac • US English (High)", "en-US", "Neutral/Female", "high", "lessac", "Piper high quality US English voice (en_US-lessac-high).", 108.6),
        piperVoice("en_US-libritts-high", "LibriTTS High (US)", "LibriTTS • US English (High • 904 speakers)", "en-US", "Multi-speaker", "high", "libritts", "Piper high quality US English multi-speaker model (904 speakers; uses default speaker).", 130.3),
        piperVoice("en_US-libritts_r-medium", "LibriTTS-R (US)", "LibriTTS-R • US English (Medium • 904 speakers)", "en-US", "Multi-speaker", "medium", "libritts_r", "Piper medium quality US English multi-speaker model (904 speakers; uses default speaker).", 74.9),
        piperVoice("en_US-ljspeech-high", "LJSpeech High (US)", "LJSpeech • US English (High)", "en-US", "Female", "high", "ljspeech", "Piper high quality US English voice (en_US-ljspeech-high).", 108.9),
        piperVoice("en_US-ljspeech-medium", "LJSpeech (US)", "LJSpeech • US English (Medium)", "en-US", "Female", "medium", "ljspeech", "Piper medium quality US English voice (en_US-ljspeech-medium).", 60.6),
        piperVoice("en_US-norman-medium", "Norman (US)", "Norman • US English (Medium)", "en-US", "Male", "medium", "norman", "Piper medium quality US English voice (en_US-norman-medium).", 60.6),
        piperVoice("en_US-reza_ibrahim-medium", "Reza Ibrahim (US)", "Reza Ibrahim • US English (Medium)", "en-US", "Male", "medium", "reza_ibrahim", "Piper medium quality US English voice (en_US-reza_ibrahim-medium).", 60.6),
        piperVoice("en_US-ryan-high", "Ryan High (US)", "Ryan • US English (High)", "en-US", "Male", "high", "ryan", "Piper high quality US English voice (en_US-ryan-high).", 115.2),
        piperVoice("en_US-ryan-low", "Ryan Low (US)", "Ryan • US English (Low)", "en-US", "Male", "low", "ryan", "Piper low quality US English voice (en_US-ryan-low).", 60.2),
        piperVoice("en_US-sam-medium", "Sam (US)", "Sam • US English (Medium)", "en-US", "Male", "medium", "sam", "Piper medium quality US English voice (en_US-sam-medium).", 60.0),
        piperVoice("ar_JO-kareem-low", "Kareem Low (ar-JO)", "Kareem • Arabic (Jordan) (Low)", "ar-JO", "Neutral", "low", "kareem", "Piper low quality Arabic (Jordan) voice (ar_JO-kareem-low).", 60.3),
        piperVoice("ar_JO-kareem-medium", "Kareem (ar-JO)", "Kareem • Arabic (Jordan) (Medium)", "ar-JO", "Neutral", "medium", "kareem", "Piper medium quality Arabic (Jordan) voice (ar_JO-kareem-medium).", 60.3),
        piperVoice("ca_ES-upc_ona-medium", "Upc Ona (ca-ES)", "Upc Ona • Catalan (Spain) (Medium)", "ca-ES", "Neutral", "medium", "upc_ona", "Piper medium quality Catalan (Spain) voice (ca_ES-upc_ona-medium).", 60.3),
        piperVoice("ca_ES-upc_ona-x_low", "Upc Ona X Low (ca-ES)", "Upc Ona • Catalan (Spain) (X Low)", "ca-ES", "Neutral", "x_low", "upc_ona", "Piper x_low quality Catalan (Spain) voice (ca_ES-upc_ona-x_low).", 19.7),
        piperVoice("ca_ES-upc_pau-x_low", "Upc Pau X Low (ca-ES)", "Upc Pau • Catalan (Spain) (X Low)", "ca-ES", "Neutral", "x_low", "upc_pau", "Piper x_low quality Catalan (Spain) voice (ca_ES-upc_pau-x_low).", 26.8),
        piperVoice("cs_CZ-jirka-low", "Jirka Low (cs-CZ)", "Jirka • Czech (Czech Republic) (Low)", "cs-CZ", "Neutral", "low", "jirka", "Piper low quality Czech (Czech Republic) voice (cs_CZ-jirka-low).", 60.3),
        piperVoice("cs_CZ-jirka-medium", "Jirka (cs-CZ)", "Jirka • Czech (Czech Republic) (Medium)", "cs-CZ", "Neutral", "medium", "jirka", "Piper medium quality Czech (Czech Republic) voice (cs_CZ-jirka-medium).", 60.3),
        piperVoice("cy_GB-bu_tts-medium", "Bu Tts (cy-GB)", "Bu Tts • Welsh (Great Britain) (Medium • 7 speakers)", "cy-GB", "Multi-speaker", "medium", "bu_tts", "Piper medium quality Welsh (Great Britain) multi-speaker model (7 speakers; uses default speaker).", 73.5),
        piperVoice("cy_GB-gwryw_gogleddol-medium", "Gwryw Gogleddol (cy-GB)", "Gwryw Gogleddol • Welsh (Great Britain) (Medium)", "cy-GB", "Neutral", "medium", "gwryw_gogleddol", "Piper medium quality Welsh (Great Britain) voice (cy_GB-gwryw_gogleddol-medium).", 60.6),
        piperVoice("da_DK-talesyntese-medium", "Talesyntese (da-DK)", "Talesyntese • Danish (Denmark) (Medium)", "da-DK", "Neutral", "medium", "talesyntese", "Piper medium quality Danish (Denmark) voice (da_DK-talesyntese-medium).", 60.3),
        piperVoice("de_DE-eva_k-x_low", "Eva K X Low (de-DE)", "Eva K • German (Germany) (X Low)", "de-DE", "Neutral", "x_low", "eva_k", "Piper x_low quality German (Germany) voice (de_DE-eva_k-x_low).", 19.7),
        piperVoice("de_DE-karlsson-low", "Karlsson Low (de-DE)", "Karlsson • German (Germany) (Low)", "de-DE", "Neutral", "low", "karlsson", "Piper low quality German (Germany) voice (de_DE-karlsson-low).", 60.2),
        piperVoice("de_DE-kerstin-low", "Kerstin Low (de-DE)", "Kerstin • German (Germany) (Low)", "de-DE", "Neutral", "low", "kerstin", "Piper low quality German (Germany) voice (de_DE-kerstin-low).", 60.2),
        piperVoice("de_DE-mls-medium", "MLS (de-DE)", "MLS • German (Germany) (Medium • 236 speakers)", "de-DE", "Multi-speaker", "medium", "mls", "Piper medium quality German (Germany) multi-speaker model (236 speakers; uses default speaker).", 73.4),
        piperVoice("de_DE-pavoque-low", "Pavoque Low (de-DE)", "Pavoque • German (Germany) (Low)", "de-DE", "Neutral", "low", "pavoque", "Piper low quality German (Germany) voice (de_DE-pavoque-low).", 60.2),
        piperVoice("de_DE-ramona-low", "Ramona Low (de-DE)", "Ramona • German (Germany) (Low)", "de-DE", "Neutral", "low", "ramona", "Piper low quality German (Germany) voice (de_DE-ramona-low).", 60.2),
        piperVoice("de_DE-thorsten-high", "Thorsten High (de-DE)", "Thorsten • German (Germany) (High)", "de-DE", "Neutral", "high", "thorsten", "Piper high quality German (Germany) voice (de_DE-thorsten-high).", 108.6),
        piperVoice("de_DE-thorsten-low", "Thorsten Low (de-DE)", "Thorsten • German (Germany) (Low)", "de-DE", "Neutral", "low", "thorsten", "Piper low quality German (Germany) voice (de_DE-thorsten-low).", 60.2),
        piperVoice("de_DE-thorsten-medium", "Thorsten (de-DE)", "Thorsten • German (Germany) (Medium)", "de-DE", "Neutral", "medium", "thorsten", "Piper medium quality German (Germany) voice (de_DE-thorsten-medium).", 60.3),
        piperVoice("de_DE-thorsten_emotional-medium", "Thorsten Emotional (de-DE)", "Thorsten Emotional • German (Germany) (Medium • 8 speakers)", "de-DE", "Multi-speaker", "medium", "thorsten_emotional", "Piper medium quality German (Germany) multi-speaker model (8 speakers; uses default speaker).", 73.2),
        piperVoice("el_GR-rapunzelina-low", "Rapunzelina Low (el-GR)", "Rapunzelina • Greek (Greece) (Low)", "el-GR", "Neutral", "low", "rapunzelina", "Piper low quality Greek (Greece) voice (el_GR-rapunzelina-low).", 60.2),
        piperVoice("es_AR-daniela-high", "Daniela High (es-AR)", "Daniela • Spanish (Argentina) (High)", "es-AR", "Neutral", "high", "daniela", "Piper high quality Spanish (Argentina) voice (es_AR-daniela-high).", 108.9),
        piperVoice("es_ES-carlfm-x_low", "Carlfm X Low (es-ES)", "Carlfm • Spanish (Spain) (X Low)", "es-ES", "Neutral", "x_low", "carlfm", "Piper x_low quality Spanish (Spain) voice (es_ES-carlfm-x_low).", 26.8),
        piperVoice("es_ES-davefx-medium", "Davefx (es-ES)", "Davefx • Spanish (Spain) (Medium)", "es-ES", "Neutral", "medium", "davefx", "Piper medium quality Spanish (Spain) voice (es_ES-davefx-medium).", 60.3),
        piperVoice("es_ES-mls_10246-low", "MLS 10246 Low (es-ES)", "MLS 10246 • Spanish (Spain) (Low)", "es-ES", "Neutral", "low", "mls_10246", "Piper low quality Spanish (Spain) voice (es_ES-mls_10246-low).", 60.2),
        piperVoice("es_ES-mls_9972-low", "MLS 9972 Low (es-ES)", "MLS 9972 • Spanish (Spain) (Low)", "es-ES", "Neutral", "low", "mls_9972", "Piper low quality Spanish (Spain) voice (es_ES-mls_9972-low).", 60.2),
        piperVoice("es_ES-sharvard-medium", "Sharvard (es-ES)", "Sharvard • Spanish (Spain) (Medium • 2 speakers)", "es-ES", "Multi-speaker", "medium", "sharvard", "Piper medium quality Spanish (Spain) multi-speaker model (2 speakers; uses default speaker).", 73.2),
        piperVoice("es_MX-ald-medium", "Ald (es-MX)", "Ald • Spanish (Mexico) (Medium)", "es-MX", "Neutral", "medium", "ald", "Piper medium quality Spanish (Mexico) voice (es_MX-ald-medium).", 60.3),
        piperVoice("es_MX-claude-high", "Claude High (es-MX)", "Claude • Spanish (Mexico) (High)", "es-MX", "Neutral", "high", "claude", "Piper high quality Spanish (Mexico) voice (es_MX-claude-high).", 60.2),
        piperVoice("fa_IR-amir-medium", "Amir (fa-IR)", "Amir • Farsi (Iran) (Medium)", "fa-IR", "Neutral", "medium", "amir", "Piper medium quality Farsi (Iran) voice (fa_IR-amir-medium).", 60.6),
        piperVoice("fa_IR-ganji-medium", "Ganji (fa-IR)", "Ganji • Farsi (Iran) (Medium)", "fa-IR", "Neutral", "medium", "ganji", "Piper medium quality Farsi (Iran) voice (fa_IR-ganji-medium).", 60.6),
        piperVoice("fa_IR-ganji_adabi-medium", "Ganji Adabi (fa-IR)", "Ganji Adabi • Farsi (Iran) (Medium)", "fa-IR", "Neutral", "medium", "ganji_adabi", "Piper medium quality Farsi (Iran) voice (fa_IR-ganji_adabi-medium).", 60.6),
        piperVoice("fa_IR-gyro-medium", "Gyro (fa-IR)", "Gyro • Farsi (Iran) (Medium)", "fa-IR", "Neutral", "medium", "gyro", "Piper medium quality Farsi (Iran) voice (fa_IR-gyro-medium).", 60.2),
        piperVoice("fa_IR-reza_ibrahim-medium", "Reza Ibrahim (fa-IR)", "Reza Ibrahim • Farsi (Iran) (Medium)", "fa-IR", "Male", "medium", "reza_ibrahim", "Piper medium quality Farsi (Iran) voice (fa_IR-reza_ibrahim-medium).", 60.6),
        piperVoice("fi_FI-harri-low", "Harri Low (fi-FI)", "Harri • Finnish (Finland) (Low)", "fi-FI", "Neutral", "low", "harri", "Piper low quality Finnish (Finland) voice (fi_FI-harri-low).", 66.6),
        piperVoice("fi_FI-harri-medium", "Harri (fi-FI)", "Harri • Finnish (Finland) (Medium)", "fi-FI", "Neutral", "medium", "harri", "Piper medium quality Finnish (Finland) voice (fi_FI-harri-medium).", 60.3),
        piperVoice("fr_FR-gilles-low", "Gilles Low (fr-FR)", "Gilles • French (France) (Low)", "fr-FR", "Neutral", "low", "gilles", "Piper low quality French (France) voice (fr_FR-gilles-low).", 60.2),
        piperVoice("fr_FR-mls-medium", "MLS (fr-FR)", "MLS • French (France) (Medium • 125 speakers)", "fr-FR", "Multi-speaker", "medium", "mls", "Piper medium quality French (France) multi-speaker model (125 speakers; uses default speaker).", 73.2),
        piperVoice("fr_FR-mls_1840-low", "MLS 1840 Low (fr-FR)", "MLS 1840 • French (France) (Low)", "fr-FR", "Neutral", "low", "mls_1840", "Piper low quality French (France) voice (fr_FR-mls_1840-low).", 60.2),
        piperVoice("fr_FR-siwis-low", "Siwis Low (fr-FR)", "Siwis • French (France) (Low)", "fr-FR", "Neutral", "low", "siwis", "Piper low quality French (France) voice (fr_FR-siwis-low).", 26.8),
        piperVoice("fr_FR-siwis-medium", "Siwis (fr-FR)", "Siwis • French (France) (Medium)", "fr-FR", "Neutral", "medium", "siwis", "Piper medium quality French (France) voice (fr_FR-siwis-medium).", 60.3),
        piperVoice("fr_FR-tom-medium", "Tom (fr-FR)", "Tom • French (France) (Medium)", "fr-FR", "Neutral", "medium", "tom", "Piper medium quality French (France) voice (fr_FR-tom-medium).", 60.6),
        piperVoice("fr_FR-upmc-medium", "UPMC (fr-FR)", "UPMC • French (France) (Medium • 2 speakers)", "fr-FR", "Multi-speaker", "medium", "upmc", "Piper medium quality French (France) multi-speaker model (2 speakers; uses default speaker).", 73.2),
        piperVoice("hi_IN-pratham-medium", "Pratham (hi-IN)", "Pratham • Hindi (India) (Medium)", "hi-IN", "Neutral", "medium", "pratham", "Piper medium quality Hindi (India) voice (hi_IN-pratham-medium).", 60.6),
        piperVoice("hi_IN-priyamvada-medium", "Priyamvada (hi-IN)", "Priyamvada • Hindi (India) (Medium)", "hi-IN", "Neutral", "medium", "priyamvada", "Piper medium quality Hindi (India) voice (hi_IN-priyamvada-medium).", 60.6),
        piperVoice("hu_HU-anna-medium", "Anna (hu-HU)", "Anna • Hungarian (Hungary) (Medium)", "hu-HU", "Neutral", "medium", "anna", "Piper medium quality Hungarian (Hungary) voice (hu_HU-anna-medium).", 60.3),
        piperVoice("hu_HU-berta-medium", "Berta (hu-HU)", "Berta • Hungarian (Hungary) (Medium)", "hu-HU", "Neutral", "medium", "berta", "Piper medium quality Hungarian (Hungary) voice (hu_HU-berta-medium).", 60.3),
        piperVoice("hu_HU-imre-medium", "Imre (hu-HU)", "Imre • Hungarian (Hungary) (Medium)", "hu-HU", "Neutral", "medium", "imre", "Piper medium quality Hungarian (Hungary) voice (hu_HU-imre-medium).", 60.3),
        piperVoice("is_IS-bui-medium", "Bui (is-IS)", "Bui • Icelandic (Iceland) (Medium)", "is-IS", "Neutral", "medium", "bui", "Piper medium quality Icelandic (Iceland) voice (is_IS-bui-medium).", 73.0),
        piperVoice("is_IS-salka-medium", "Salka (is-IS)", "Salka • Icelandic (Iceland) (Medium)", "is-IS", "Neutral", "medium", "salka", "Piper medium quality Icelandic (Iceland) voice (is_IS-salka-medium).", 73.0),
        piperVoice("is_IS-steinn-medium", "Steinn (is-IS)", "Steinn • Icelandic (Iceland) (Medium)", "is-IS", "Neutral", "medium", "steinn", "Piper medium quality Icelandic (Iceland) voice (is_IS-steinn-medium).", 73.0),
        piperVoice("is_IS-ugla-medium", "Ugla (is-IS)", "Ugla • Icelandic (Iceland) (Medium)", "is-IS", "Neutral", "medium", "ugla", "Piper medium quality Icelandic (Iceland) voice (is_IS-ugla-medium).", 73.0),
        piperVoice("it_IT-paola-medium", "Paola (it-IT)", "Paola • Italian (Italy) (Medium)", "it-IT", "Neutral", "medium", "paola", "Piper medium quality Italian (Italy) voice (it_IT-paola-medium).", 60.6),
        piperVoice("it_IT-riccardo-x_low", "Riccardo X Low (it-IT)", "Riccardo • Italian (Italy) (X Low)", "it-IT", "Neutral", "x_low", "riccardo", "Piper x_low quality Italian (Italy) voice (it_IT-riccardo-x_low).", 26.8),
        piperVoice("ka_GE-natia-medium", "Natia (ka-GE)", "Natia • Georgian (Georgia) (Medium)", "ka-GE", "Neutral", "medium", "natia", "Piper medium quality Georgian (Georgia) voice (ka_GE-natia-medium).", 60.3),
        piperVoice("kk_KZ-iseke-x_low", "Iseke X Low (kk-KZ)", "Iseke • Kazakh (Kazakhstan) (X Low)", "kk-KZ", "Neutral", "x_low", "iseke", "Piper x_low quality Kazakh (Kazakhstan) voice (kk_KZ-iseke-x_low).", 26.8),
        piperVoice("kk_KZ-issai-high", "Issai High (kk-KZ)", "Issai • Kazakh (Kazakhstan) (High • 6 speakers)", "kk-KZ", "Multi-speaker", "high", "issai", "Piper high quality Kazakh (Kazakhstan) multi-speaker model (6 speakers; uses default speaker).", 121.9),
        piperVoice("kk_KZ-raya-x_low", "Raya X Low (kk-KZ)", "Raya • Kazakh (Kazakhstan) (X Low)", "kk-KZ", "Neutral", "x_low", "raya", "Piper x_low quality Kazakh (Kazakhstan) voice (kk_KZ-raya-x_low).", 26.8),
        piperVoice("lb_LU-marylux-medium", "Marylux (lb-LU)", "Marylux • Luxembourgish (Luxembourg) (Medium)", "lb-LU", "Neutral", "medium", "marylux", "Piper medium quality Luxembourgish (Luxembourg) voice (lb_LU-marylux-medium).", 60.3),
        piperVoice("lv_LV-aivars-medium", "Aivars (lv-LV)", "Aivars • Latvian (Latvia) (Medium)", "lv-LV", "Neutral", "medium", "aivars", "Piper medium quality Latvian (Latvia) voice (lv_LV-aivars-medium).", 60.6),
        piperVoice("ml_IN-arjun-medium", "Arjun (ml-IN)", "Arjun • Malayalam (India) (Medium)", "ml-IN", "Neutral", "medium", "arjun", "Piper medium quality Malayalam (India) voice (ml_IN-arjun-medium).", 60.0),
        piperVoice("ml_IN-meera-medium", "Meera (ml-IN)", "Meera • Malayalam (India) (Medium)", "ml-IN", "Neutral", "medium", "meera", "Piper medium quality Malayalam (India) voice (ml_IN-meera-medium).", 60.0),
        piperVoice("ne_NP-chitwan-medium", "Chitwan (ne-NP)", "Chitwan • Nepali (Nepal) (Medium)", "ne-NP", "Neutral", "medium", "chitwan", "Piper medium quality Nepali (Nepal) voice (ne_NP-chitwan-medium).", 60.0),
        piperVoice("ne_NP-google-medium", "Google (ne-NP)", "Google • Nepali (Nepal) (Medium • 18 speakers)", "ne-NP", "Multi-speaker", "medium", "google", "Piper medium quality Nepali (Nepal) multi-speaker model (18 speakers; uses default speaker).", 73.2),
        piperVoice("ne_NP-google-x_low", "Google X Low (ne-NP)", "Google • Nepali (Nepal) (X Low • 18 speakers)", "ne-NP", "Multi-speaker", "x_low", "google", "Piper x_low quality Nepali (Nepal) multi-speaker model (18 speakers; uses default speaker).", 26.4),
        piperVoice("nl_BE-nathalie-medium", "Nathalie (nl-BE)", "Nathalie • Dutch (Belgium) (Medium)", "nl-BE", "Neutral", "medium", "nathalie", "Piper medium quality Dutch (Belgium) voice (nl_BE-nathalie-medium).", 60.3),
        piperVoice("nl_BE-nathalie-x_low", "Nathalie X Low (nl-BE)", "Nathalie • Dutch (Belgium) (X Low)", "nl-BE", "Neutral", "x_low", "nathalie", "Piper x_low quality Dutch (Belgium) voice (nl_BE-nathalie-x_low).", 19.7),
        piperVoice("nl_BE-rdh-medium", "Rdh (nl-BE)", "Rdh • Dutch (Belgium) (Medium)", "nl-BE", "Neutral", "medium", "rdh", "Piper medium quality Dutch (Belgium) voice (nl_BE-rdh-medium).", 60.2),
        piperVoice("nl_BE-rdh-x_low", "Rdh X Low (nl-BE)", "Rdh • Dutch (Belgium) (X Low)", "nl-BE", "Neutral", "x_low", "rdh", "Piper x_low quality Dutch (Belgium) voice (nl_BE-rdh-x_low).", 19.7),
        piperVoice("nl_NL-mls-medium", "MLS (nl-NL)", "MLS • Dutch (Netherlands) (Medium • 52 speakers)", "nl-NL", "Multi-speaker", "medium", "mls", "Piper medium quality Dutch (Netherlands) multi-speaker model (52 speakers; uses default speaker).", 73.0),
        piperVoice("nl_NL-mls_5809-low", "MLS 5809 Low (nl-NL)", "MLS 5809 • Dutch (Netherlands) (Low)", "nl-NL", "Neutral", "low", "mls_5809", "Piper low quality Dutch (Netherlands) voice (nl_NL-mls_5809-low).", 60.2),
        piperVoice("nl_NL-mls_7432-low", "MLS 7432 Low (nl-NL)", "MLS 7432 • Dutch (Netherlands) (Low)", "nl-NL", "Neutral", "low", "mls_7432", "Piper low quality Dutch (Netherlands) voice (nl_NL-mls_7432-low).", 60.2),
        piperVoice("nl_NL-pim-medium", "Pim (nl-NL)", "Pim • Dutch (Netherlands) (Medium)", "nl-NL", "Neutral", "medium", "pim", "Piper medium quality Dutch (Netherlands) voice (nl_NL-pim-medium).", 60.6),
        piperVoice("nl_NL-ronnie-medium", "Ronnie (nl-NL)", "Ronnie • Dutch (Netherlands) (Medium)", "nl-NL", "Neutral", "medium", "ronnie", "Piper medium quality Dutch (Netherlands) voice (nl_NL-ronnie-medium).", 60.0),
        piperVoice("no_NO-talesyntese-medium", "Talesyntese (no-NO)", "Talesyntese • Norwegian (Norway) (Medium)", "no-NO", "Neutral", "medium", "talesyntese", "Piper medium quality Norwegian (Norway) voice (no_NO-talesyntese-medium).", 60.3),
        piperVoice("pl_PL-darkman-medium", "Darkman (pl-PL)", "Darkman • Polish (Poland) (Medium)", "pl-PL", "Neutral", "medium", "darkman", "Piper medium quality Polish (Poland) voice (pl_PL-darkman-medium).", 60.3),
        piperVoice("pl_PL-gosia-medium", "Gosia (pl-PL)", "Gosia • Polish (Poland) (Medium)", "pl-PL", "Neutral", "medium", "gosia", "Piper medium quality Polish (Poland) voice (pl_PL-gosia-medium).", 60.3),
        piperVoice("pl_PL-mc_speech-medium", "Mc Speech (pl-PL)", "Mc Speech • Polish (Poland) (Medium)", "pl-PL", "Neutral", "medium", "mc_speech", "Piper medium quality Polish (Poland) voice (pl_PL-mc_speech-medium).", 60.3),
        piperVoice("pl_PL-mls_6892-low", "MLS 6892 Low (pl-PL)", "MLS 6892 • Polish (Poland) (Low)", "pl-PL", "Neutral", "low", "mls_6892", "Piper low quality Polish (Poland) voice (pl_PL-mls_6892-low).", 60.2),
        piperVoice("pt_BR-cadu-medium", "Cadu (pt-BR)", "Cadu • Portuguese (Brazil) (Medium)", "pt-BR", "Neutral", "medium", "cadu", "Piper medium quality Portuguese (Brazil) voice (pt_BR-cadu-medium).", 60.0),
        piperVoice("pt_BR-edresson-low", "Edresson Low (pt-BR)", "Edresson • Portuguese (Brazil) (Low)", "pt-BR", "Neutral", "low", "edresson", "Piper low quality Portuguese (Brazil) voice (pt_BR-edresson-low).", 60.2),
        piperVoice("pt_BR-faber-medium", "Faber (pt-BR)", "Faber • Portuguese (Brazil) (Medium)", "pt-BR", "Neutral", "medium", "faber", "Piper medium quality Portuguese (Brazil) voice (pt_BR-faber-medium).", 60.3),
        piperVoice("pt_BR-jeff-medium", "Jeff (pt-BR)", "Jeff • Portuguese (Brazil) (Medium)", "pt-BR", "Neutral", "medium", "jeff", "Piper medium quality Portuguese (Brazil) voice (pt_BR-jeff-medium).", 60.0),
        piperVoice("pt_PT-tugão-medium", "Tugão (pt-PT)", "Tugão • Portuguese (Portugal) (Medium)", "pt-PT", "Neutral", "medium", "tugão", "Piper medium quality Portuguese (Portugal) voice (pt_PT-tugão-medium).", 60.3),
        piperVoice("ro_RO-mihai-medium", "Mihai (ro-RO)", "Mihai • Romanian (Romania) (Medium)", "ro-RO", "Neutral", "medium", "mihai", "Piper medium quality Romanian (Romania) voice (ro_RO-mihai-medium).", 60.3),
        piperVoice("ru_RU-denis-medium", "Denis (ru-RU)", "Denis • Russian (Russia) (Medium)", "ru-RU", "Neutral", "medium", "denis", "Piper medium quality Russian (Russia) voice (ru_RU-denis-medium).", 60.3),
        piperVoice("ru_RU-dmitri-medium", "Dmitri (ru-RU)", "Dmitri • Russian (Russia) (Medium)", "ru-RU", "Neutral", "medium", "dmitri", "Piper medium quality Russian (Russia) voice (ru_RU-dmitri-medium).", 60.3),
        piperVoice("ru_RU-irina-medium", "Irina (ru-RU)", "Irina • Russian (Russia) (Medium)", "ru-RU", "Neutral", "medium", "irina", "Piper medium quality Russian (Russia) voice (ru_RU-irina-medium).", 60.3),
        piperVoice("ru_RU-ruslan-medium", "Ruslan (ru-RU)", "Ruslan • Russian (Russia) (Medium)", "ru-RU", "Neutral", "medium", "ruslan", "Piper medium quality Russian (Russia) voice (ru_RU-ruslan-medium).", 60.3),
        piperVoice("sk_SK-lili-medium", "Lili (sk-SK)", "Lili • Slovak (Slovakia) (Medium)", "sk-SK", "Neutral", "medium", "lili", "Piper medium quality Slovak (Slovakia) voice (sk_SK-lili-medium).", 60.3),
        piperVoice("sl_SI-artur-medium", "Artur (sl-SI)", "Artur • Slovenian (Slovenia) (Medium)", "sl-SI", "Neutral", "medium", "artur", "Piper medium quality Slovenian (Slovenia) voice (sl_SI-artur-medium).", 60.3),
        piperVoice("sr_RS-serbski_institut-medium", "Serbski Institut (sr-RS)", "Serbski Institut • Serbian (Serbia) (Medium • 2 speakers)", "sr-RS", "Multi-speaker", "medium", "serbski_institut", "Piper medium quality Serbian (Serbia) multi-speaker model (2 speakers; uses default speaker).", 73.2),
        piperVoice("sv_SE-lisa-medium", "Lisa (sv-SE)", "Lisa • Swedish (Sweden) (Medium)", "sv-SE", "Neutral", "medium", "lisa", "Piper medium quality Swedish (Sweden) voice (sv_SE-lisa-medium).", 60.6),
        piperVoice("sv_SE-nst-medium", "NST (sv-SE)", "NST • Swedish (Sweden) (Medium)", "sv-SE", "Neutral", "medium", "nst", "Piper medium quality Swedish (Sweden) voice (sv_SE-nst-medium).", 60.2),
        piperVoice("sw_CD-lanfrica-medium", "Lanfrica (sw-CD)", "Lanfrica • Swahili (Democratic Republic of the Congo) (Medium)", "sw-CD", "Neutral", "medium", "lanfrica", "Piper medium quality Swahili (Democratic Republic of the Congo) voice (sw_CD-lanfrica-medium).", 60.3),
        piperVoice("tr_TR-dfki-medium", "DFKI (tr-TR)", "DFKI • Turkish (Turkey) (Medium)", "tr-TR", "Neutral", "medium", "dfki", "Piper medium quality Turkish (Turkey) voice (tr_TR-dfki-medium).", 60.3),
        piperVoice("tr_TR-fahrettin-medium", "Fahrettin (tr-TR)", "Fahrettin • Turkish (Turkey) (Medium)", "tr-TR", "Neutral", "medium", "fahrettin", "Piper medium quality Turkish (Turkey) voice (tr_TR-fahrettin-medium).", 60.3),
        piperVoice("tr_TR-fettah-medium", "Fettah (tr-TR)", "Fettah • Turkish (Turkey) (Medium)", "tr-TR", "Neutral", "medium", "fettah", "Piper medium quality Turkish (Turkey) voice (tr_TR-fettah-medium).", 60.3),
        piperVoice("uk_UA-lada-x_low", "Lada X Low (uk-UA)", "Lada • Ukrainian (Ukraine) (X Low)", "uk-UA", "Neutral", "x_low", "lada", "Piper x_low quality Ukrainian (Ukraine) voice (uk_UA-lada-x_low).", 19.7),
        piperVoice("uk_UA-ukrainian_tts-medium", "Ukrainian Tts (uk-UA)", "Ukrainian Tts • Ukrainian (Ukraine) (Medium • 3 speakers)", "uk-UA", "Multi-speaker", "medium", "ukrainian_tts", "Piper medium quality Ukrainian (Ukraine) multi-speaker model (3 speakers; uses default speaker).", 73.2),
        piperVoice("vi_VN-25hours_single-low", "25hours Single Low (vi-VN)", "25hours Single • Vietnamese (Vietnam) (Low)", "vi-VN", "Neutral", "low", "25hours_single", "Piper low quality Vietnamese (Vietnam) voice (vi_VN-25hours_single-low).", 60.2),
        piperVoice("vi_VN-vais1000-medium", "Vais1000 (vi-VN)", "Vais1000 • Vietnamese (Vietnam) (Medium)", "vi-VN", "Neutral", "medium", "vais1000", "Piper medium quality Vietnamese (Vietnam) voice (vi_VN-vais1000-medium).", 60.3),
        piperVoice("vi_VN-vivos-x_low", "Vivos X Low (vi-VN)", "Vivos • Vietnamese (Vietnam) (X Low • 65 speakers)", "vi-VN", "Multi-speaker", "x_low", "vivos", "Piper x_low quality Vietnamese (Vietnam) multi-speaker model (65 speakers; uses default speaker).", 26.5),
        piperVoice("zh_CN-huayan-medium", "Huayan (zh-CN)", "Huayan • Chinese (China) (Medium)", "zh-CN", "Neutral", "medium", "huayan", "Piper medium quality Chinese (China) voice (zh_CN-huayan-medium).", 60.3),
        piperVoice("zh_CN-huayan-x_low", "Huayan X Low (zh-CN)", "Huayan • Chinese (China) (X Low)", "zh-CN", "Neutral", "x_low", "huayan", "Piper x_low quality Chinese (China) voice (zh_CN-huayan-x_low).", 19.7)
    )

    val KOKORO_VOICES = listOf(
        // Curated & flagship US English voices
        kokoroVoice("af_bella", "Bella (US)", "Bella • Kokoro US (Soft Female)", "en-US", "Female", "Expressive, delicate female voice with natural cadence."),
        kokoroVoice("af_sarah", "Sarah (US)", "Sarah • Kokoro US (Bright Female)", "en-US", "Female", "Lively, clear female voice."),
        kokoroVoice("am_adam", "Adam (US)", "Adam • Kokoro US (Deep Male)", "en-US", "Male", "Warm, authoritative baritone male voice."),
        kokoroVoice("am_michael", "Michael (US)", "Michael • Kokoro US (Standard Male)", "en-US", "Male", "Evenly paced, natural conversational male voice."),
        kokoroVoice("af_heart", "Heart (US)", "Heart • Kokoro US (Warm Female)", "en-US", "Female", "Warm, natural, highly rated flagship US English female voice."),
        kokoroVoice("af_alloy", "Alloy (US)", "Alloy • Kokoro US (Balanced Female)", "en-US", "Female", "Balanced, clear US English female voice."),
        kokoroVoice("af_aoede", "Aoede (US)", "Aoede • Kokoro US (Melodic Female)", "en-US", "Female", "Smooth, melodic US English female voice."),
        kokoroVoice("af_jessica", "Jessica (US)", "Jessica • Kokoro US (Clear Female)", "en-US", "Female", "Clean, articulate US English female voice."),
        kokoroVoice("af_kore", "Kore (US)", "Kore • Kokoro US (Crisp Female)", "en-US", "Female", "Crisp, steady US English female voice."),
        kokoroVoice("af_nicole", "Nicole (US)", "Nicole • Kokoro US (Gentle Female)", "en-US", "Female", "Gentle, relaxed US English female voice."),
        kokoroVoice("af_nova", "Nova (US)", "Nova • Kokoro US (Modern Female)", "en-US", "Female", "Bright, contemporary US English female voice."),
        kokoroVoice("af_river", "River (US)", "River • Kokoro US (Calm Female)", "en-US", "Female", "Calm, measured US English female voice."),
        kokoroVoice("af_sky", "Sky (US)", "Sky • Kokoro US (Light Female)", "en-US", "Female", "Light, airy US English female voice."),
        kokoroVoice("am_echo", "Echo (US)", "Echo • Kokoro US (Resonant Male)", "en-US", "Male", "Resonant, steady US English male voice."),
        kokoroVoice("am_eric", "Eric (US)", "Eric • Kokoro US (Direct Male)", "en-US", "Male", "Direct, articulate US English male voice."),
        kokoroVoice("am_fenrir", "Fenrir (US)", "Fenrir • Kokoro US (Rich Male)", "en-US", "Male", "Rich, expressive US English male voice."),
        kokoroVoice("am_liam", "Liam (US)", "Liam • Kokoro US (Friendly Male)", "en-US", "Male", "Warm, friendly US English male voice."),
        kokoroVoice("am_onyx", "Onyx (US)", "Onyx • Kokoro US (Smooth Male)", "en-US", "Male", "Smooth, grounded US English male voice."),
        kokoroVoice("am_puck", "Puck (US)", "Puck • Kokoro US (Energetic Male)", "en-US", "Male", "Lively, agile US English male voice."),
        kokoroVoice("am_santa", "Santa (US)", "Santa • Kokoro US (Jovial Male)", "en-US", "Male", "Deep, jovial storyteller US English male voice."),
        // British English voices
        kokoroVoice("bf_alice", "Alice (UK)", "Alice • Kokoro UK (Female)", "en-GB", "Female", "Polished British English female voice."),
        kokoroVoice("bf_emma", "Emma (UK)", "Emma • Kokoro UK (Female)", "en-GB", "Female", "Clear, natural British English female voice."),
        kokoroVoice("bf_isabella", "Isabella (UK)", "Isabella • Kokoro UK (Female)", "en-GB", "Female", "Refined British English female voice."),
        kokoroVoice("bf_lily", "Lily (UK)", "Lily • Kokoro UK (Female)", "en-GB", "Female", "Warm British English female voice."),
        kokoroVoice("bm_daniel", "Daniel (UK)", "Daniel • Kokoro UK (Male)", "en-GB", "Male", "Clear, articulate British English male voice."),
        kokoroVoice("bm_fable", "Fable (UK)", "Fable • Kokoro UK (Male)", "en-GB", "Male", "Expressive storytelling British English male voice."),
        kokoroVoice("bm_george", "George (UK)", "George • Kokoro UK (Male)", "en-GB", "Male", "Classic, composed British English male voice."),
        kokoroVoice("bm_lewis", "Lewis (UK)", "Lewis • Kokoro UK (Male)", "en-GB", "Male", "Steady, conversational British English male voice."),
        // Other Kokoro v1.0 voices
        kokoroVoice("ef_dora", "Dora (es)", "Dora • Kokoro Spanish (Female)", "es", "Female", "Kokoro v1.0 Spanish female voice (ef_dora)."),
        kokoroVoice("em_alex", "Alex (es)", "Alex • Kokoro Spanish (Male)", "es", "Male", "Kokoro v1.0 Spanish male voice (em_alex)."),
        kokoroVoice("em_santa", "Santa (es)", "Santa • Kokoro Spanish (Male)", "es", "Male", "Kokoro v1.0 Spanish male voice (em_santa)."),
        kokoroVoice("ff_siwis", "Siwis (fr-FR)", "Siwis • Kokoro French (Female)", "fr-FR", "Female", "Kokoro v1.0 French female voice (ff_siwis)."),
        kokoroVoice("hf_alpha", "Alpha (hi-IN)", "Alpha • Kokoro Hindi (Female)", "hi-IN", "Female", "Kokoro v1.0 Hindi female voice (hf_alpha)."),
        kokoroVoice("hf_beta", "Beta (hi-IN)", "Beta • Kokoro Hindi (Female)", "hi-IN", "Female", "Kokoro v1.0 Hindi female voice (hf_beta)."),
        kokoroVoice("hm_omega", "Omega (hi-IN)", "Omega • Kokoro Hindi (Male)", "hi-IN", "Male", "Kokoro v1.0 Hindi male voice (hm_omega)."),
        kokoroVoice("hm_psi", "Psi (hi-IN)", "Psi • Kokoro Hindi (Male)", "hi-IN", "Male", "Kokoro v1.0 Hindi male voice (hm_psi)."),
        kokoroVoice("if_sara", "Sara (it-IT)", "Sara • Kokoro Italian (Female)", "it-IT", "Female", "Kokoro v1.0 Italian female voice (if_sara)."),
        kokoroVoice("im_nicola", "Nicola (it-IT)", "Nicola • Kokoro Italian (Male)", "it-IT", "Male", "Kokoro v1.0 Italian male voice (im_nicola)."),
        kokoroVoice("jf_alpha", "Alpha (ja-JP)", "Alpha • Kokoro Japanese (Female)", "ja-JP", "Female", "Kokoro v1.0 Japanese female voice (jf_alpha)."),
        kokoroVoice("jf_gongitsune", "Gongitsune (ja-JP)", "Gongitsune • Kokoro Japanese (Female)", "ja-JP", "Female", "Kokoro v1.0 Japanese female voice (jf_gongitsune)."),
        kokoroVoice("jf_nezumi", "Nezumi (ja-JP)", "Nezumi • Kokoro Japanese (Female)", "ja-JP", "Female", "Kokoro v1.0 Japanese female voice (jf_nezumi)."),
        kokoroVoice("jf_tebukuro", "Tebukuro (ja-JP)", "Tebukuro • Kokoro Japanese (Female)", "ja-JP", "Female", "Kokoro v1.0 Japanese female voice (jf_tebukuro)."),
        kokoroVoice("jm_kumo", "Kumo (ja-JP)", "Kumo • Kokoro Japanese (Male)", "ja-JP", "Male", "Kokoro v1.0 Japanese male voice (jm_kumo)."),
        kokoroVoice("pf_dora", "Dora (pt-BR)", "Dora • Kokoro Portuguese (Female)", "pt-BR", "Female", "Kokoro v1.0 Brazilian Portuguese female voice (pf_dora)."),
        kokoroVoice("pm_alex", "Alex (pt-BR)", "Alex • Kokoro Portuguese (Male)", "pt-BR", "Male", "Kokoro v1.0 Brazilian Portuguese male voice (pm_alex)."),
        kokoroVoice("pm_santa", "Santa (pt-BR)", "Santa • Kokoro Portuguese (Male)", "pt-BR", "Male", "Kokoro v1.0 Brazilian Portuguese male voice (pm_santa)."),
        kokoroVoice("zf_xiaobei", "Xiaobei (zh-CN)", "Xiaobei • Kokoro Chinese (Female)", "zh-CN", "Female", "Kokoro v1.0 Mandarin Chinese female voice (zf_xiaobei)."),
        kokoroVoice("zf_xiaoni", "Xiaoni (zh-CN)", "Xiaoni • Kokoro Chinese (Female)", "zh-CN", "Female", "Kokoro v1.0 Mandarin Chinese female voice (zf_xiaoni)."),
        kokoroVoice("zf_xiaoxiao", "Xiaoxiao (zh-CN)", "Xiaoxiao • Kokoro Chinese (Female)", "zh-CN", "Female", "Kokoro v1.0 Mandarin Chinese female voice (zf_xiaoxiao)."),
        kokoroVoice("zf_xiaoyi", "Xiaoyi (zh-CN)", "Xiaoyi • Kokoro Chinese (Female)", "zh-CN", "Female", "Kokoro v1.0 Mandarin Chinese female voice (zf_xiaoyi)."),
        kokoroVoice("zm_yunjian", "Yunjian (zh-CN)", "Yunjian • Kokoro Chinese (Male)", "zh-CN", "Male", "Kokoro v1.0 Mandarin Chinese male voice (zm_yunjian)."),
        kokoroVoice("zm_yunxi", "Yunxi (zh-CN)", "Yunxi • Kokoro Chinese (Male)", "zh-CN", "Male", "Kokoro v1.0 Mandarin Chinese male voice (zm_yunxi)."),
        kokoroVoice("zm_yunxia", "Yunxia (zh-CN)", "Yunxia • Kokoro Chinese (Male)", "zh-CN", "Male", "Kokoro v1.0 Mandarin Chinese male voice (zm_yunxia)."),
        kokoroVoice("zm_yunyang", "Yunyang (zh-CN)", "Yunyang • Kokoro Chinese (Male)", "zh-CN", "Male", "Kokoro v1.0 Mandarin Chinese male voice (zm_yunyang).")
    )

    val SYSTEM_VOICE = TtsVoice(
        id = "system-default",
        name = "System Voice",
        displayName = "System Default Speech Engine",
        language = "System",
        gender = "System",
        engineType = TtsEngineType.SYSTEM,
        quality = "standard",
        description = "Standard system text-to-speech fallback requiring zero downloads.",
        sizeMb = 0.0
    )

    val ALL_VOICES = PIPER_VOICES + KOKORO_VOICES + listOf(SYSTEM_VOICE)

    fun findVoiceOrNull(id: String): TtsVoice? = ALL_VOICES.firstOrNull { it.id == id }

    fun findVoice(id: String): TtsVoice {
        return findVoiceOrNull(id) ?: PIPER_VOICES.first()
    }

    fun buildKokoroVoice(id: String): TtsVoice {
        findVoiceOrNull(id)?.let { return it }
        val normalized = id.trim()
        val prefix = normalized.lowercase().take(2)
        val (language, regionShort, regionLabel) = when (prefix) {
            "af", "am" -> Triple("en-US", "US", "Kokoro US")
            "bf", "bm" -> Triple("en-GB", "UK", "Kokoro UK")
            "ef", "em" -> Triple("es", "es", "Kokoro Spanish")
            "ff", "fm" -> Triple("fr-FR", "fr-FR", "Kokoro French")
            "hf", "hm" -> Triple("hi-IN", "hi-IN", "Kokoro Hindi")
            "if", "im" -> Triple("it-IT", "it-IT", "Kokoro Italian")
            "jf", "jm" -> Triple("ja-JP", "ja-JP", "Kokoro Japanese")
            "pf", "pm" -> Triple("pt-BR", "pt-BR", "Kokoro Portuguese")
            "zf", "zm" -> Triple("zh-CN", "zh-CN", "Kokoro Chinese")
            else -> Triple("en-US", "Custom", "Kokoro Custom")
        }
        val gender = when (prefix.getOrNull(1)) {
            'f' -> "Female"
            'm' -> "Male"
            else -> "Neutral"
        }
        val rawTitle = normalized.substringAfter('_', normalized)
            .split('_', '-')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.uppercaseChar() } }
            .ifBlank { normalized }
        return kokoroVoice(
            id = normalized,
            name = "$rawTitle ($regionShort)",
            displayName = "$rawTitle • $regionLabel ($gender)",
            language = language,
            gender = gender,
            description = "Custom Kokoro voice ($normalized) from configured voices file."
        )
    }

    fun getVoicesForEngine(engine: TtsEngineType): List<TtsVoice> {
        return when (engine) {
            TtsEngineType.PIPER -> PIPER_VOICES
            TtsEngineType.KOKORO -> KOKORO_VOICES
            TtsEngineType.SYSTEM -> listOf(SYSTEM_VOICE)
        }
    }
}

data class TtsPreferences(
    val selectedEngine: TtsEngineType = TtsEngineType.PIPER,
    val selectedVoiceId: String = "en_US-lessac-medium",
    val speechRate: Float = 1.0f,
    val sentenceSilence: Float = 0.2f,
    val autoDownloadVoice: Boolean = true,
    val kokoroBinaryPath: String = "",
    val kokoroVoicesPath: String = "",
    val kokoroUseCuda: Boolean = false,
    val customDownloadDir: String = "",
    val piperBinaryDownloadUrl: String = "",
    val piperVoicesBaseUrl: String = "",
    val kokoroModelUrl: String = "",
    val kokoroVoicesUrl: String = "",
    val kokoroCpuRuntimeUrl: String = "",
    val kokoroCudaRuntimeUrl: String = ""
)
