package top.rootu.dddplayer.logic

import androidx.annotation.DrawableRes
import top.rootu.dddplayer.R
import java.util.Locale

/** Languages of "Find subtitles": OpenSubtitles.com's codes. The same list as in the LampaX plugin. */
object SubtitleLanguages {

    /** [flag]: 40 px PNG from flagcdn.com (public domain). */
    data class Language(val code: String, val englishName: String, @param:DrawableRes val flag: Int) {
        /** In the [ui] language; English for the codes Android does not know. */
        fun displayName(ui: Locale): String {
            val locale = Locale.forLanguageTag(if (code == "zh-ca") "yue" else code)
            val known = locale.getDisplayLanguage(ui) != locale.language &&
                (locale.country.isEmpty() || locale.getDisplayCountry(ui) != locale.country)
            return if (known) locale.getDisplayName(ui).replaceFirstChar { it.titlecase(ui) } else englishName
        }
    }

    fun find(code: String): Language? = ALL.firstOrNull { it.code == code }

    /** Android's language code to the ones used here. */
    fun fromDevice(language: String): List<String> = when (language) {
        // Older Android answers with the obsolete codes
        "iw" -> listOf("he")
        "in" -> listOf("id")
        "nb", "nn" -> listOf("no")
        "az" -> listOf("az-az")
        "zh" -> listOf("zh-cn", "zh-tw")
        "pt" -> listOf("pt-br", "pt-pt")
        else -> listOf(language)
    }.filter { find(it) != null }

    /** SubtitleDB's own codes to the ones used here. */
    fun fromSubtitleDb(language: String): String = when (val code = language.lowercase()) {
        "zh" -> "zh-cn"
        "zt" -> "zh-tw"
        "pb" -> "pt-br"
        "pt" -> "pt-pt"
        else -> code
    }

    /** For the menu: the [chosen] ones, then the usual ones, then by name. */
    fun sorted(chosen: List<String>, ui: Locale): List<Language> {
        val first = (chosen + listOf("ru", "en", "uk")).distinct()
        val names = ALL.associateWith { it.displayName(ui) }
        return ALL.sortedWith(
            compareBy<Language> { first.indexOf(it.code).takeIf { i -> i >= 0 } ?: first.size }.thenBy { names[it] }
        )
    }

    val ALL = listOf(
        Language("ab", "Abkhazian", R.drawable.flag_ge),
        Language("af", "Afrikaans", R.drawable.flag_za),
        Language("sq", "Albanian", R.drawable.flag_al),
        Language("am", "Amharic", R.drawable.flag_et),
        Language("ar", "Arabic", R.drawable.flag_sa),
        Language("an", "Aragonese", R.drawable.flag_es),
        Language("hy", "Armenian", R.drawable.flag_am),
        Language("as", "Assamese", R.drawable.flag_in),
        Language("at", "Asturian", R.drawable.flag_es),
        Language("az-az", "Azerbaijani", R.drawable.flag_az),
        Language("eu", "Basque", R.drawable.flag_es),
        Language("be", "Belarusian", R.drawable.flag_by),
        Language("bn", "Bengali", R.drawable.flag_bd),
        Language("bs", "Bosnian", R.drawable.flag_ba),
        Language("br", "Breton", R.drawable.flag_fr),
        Language("bg", "Bulgarian", R.drawable.flag_bg),
        Language("my", "Burmese", R.drawable.flag_mm),
        Language("ca", "Catalan", R.drawable.flag_es),
        Language("ze", "Chinese bilingual", R.drawable.flag_cn),
        Language("zh-ca", "Chinese Cantonese", R.drawable.flag_hk),
        Language("zh-cn", "Chinese Simplified", R.drawable.flag_cn),
        Language("zh-tw", "Chinese Traditional", R.drawable.flag_tw),
        Language("hr", "Croatian", R.drawable.flag_hr),
        Language("cs", "Czech", R.drawable.flag_cz),
        Language("da", "Danish", R.drawable.flag_dk),
        Language("pr", "Dari", R.drawable.flag_af),
        Language("nl", "Dutch", R.drawable.flag_nl),
        Language("en", "English", R.drawable.flag_gb),
        Language("eo", "Esperanto", R.drawable.flag_un),
        Language("et", "Estonian", R.drawable.flag_ee),
        Language("ex", "Extremaduran", R.drawable.flag_es),
        Language("fi", "Finnish", R.drawable.flag_fi),
        Language("fr", "French", R.drawable.flag_fr),
        Language("gd", "Gaelic", R.drawable.flag_gb),
        Language("gl", "Galician", R.drawable.flag_es),
        Language("ka", "Georgian", R.drawable.flag_ge),
        Language("de", "German", R.drawable.flag_de),
        Language("el", "Greek", R.drawable.flag_gr),
        Language("he", "Hebrew", R.drawable.flag_il),
        Language("hi", "Hindi", R.drawable.flag_in),
        Language("hu", "Hungarian", R.drawable.flag_hu),
        Language("is", "Icelandic", R.drawable.flag_is),
        Language("ig", "Igbo", R.drawable.flag_ng),
        Language("id", "Indonesian", R.drawable.flag_id),
        Language("ia", "Interlingua", R.drawable.flag_fr),
        Language("ga", "Irish", R.drawable.flag_ie),
        Language("it", "Italian", R.drawable.flag_it),
        Language("ja", "Japanese", R.drawable.flag_jp),
        Language("kn", "Kannada", R.drawable.flag_in),
        Language("kk", "Kazakh", R.drawable.flag_kz),
        Language("km", "Khmer", R.drawable.flag_kh),
        Language("ko", "Korean", R.drawable.flag_kr),
        Language("ku", "Kurdish", R.drawable.flag_iq),
        Language("lv", "Latvian", R.drawable.flag_lv),
        Language("lt", "Lithuanian", R.drawable.flag_lt),
        Language("lb", "Luxembourgish", R.drawable.flag_lu),
        Language("mk", "Macedonian", R.drawable.flag_mk),
        Language("ms", "Malay", R.drawable.flag_my),
        Language("ml", "Malayalam", R.drawable.flag_in),
        Language("ma", "Manipuri", R.drawable.flag_in),
        Language("mr", "Marathi", R.drawable.flag_in),
        Language("mn", "Mongolian", R.drawable.flag_mn),
        Language("me", "Montenegrin", R.drawable.flag_me),
        Language("nv", "Navajo", R.drawable.flag_us),
        Language("ne", "Nepali", R.drawable.flag_np),
        Language("se", "Northern Sami", R.drawable.flag_no),
        Language("no", "Norwegian", R.drawable.flag_no),
        Language("oc", "Occitan", R.drawable.flag_fr),
        Language("or", "Odia", R.drawable.flag_in),
        Language("fa", "Persian", R.drawable.flag_ir),
        Language("pl", "Polish", R.drawable.flag_pl),
        Language("pt-pt", "Portuguese European", R.drawable.flag_pt),
        Language("pt-br", "Portuguese Brazilian", R.drawable.flag_br),
        Language("pm", "Portuguese Mozambique", R.drawable.flag_mz),
        Language("ps", "Pushto", R.drawable.flag_af),
        Language("ro", "Romanian", R.drawable.flag_ro),
        Language("ru", "Russian", R.drawable.flag_ru),
        Language("sx", "Santali", R.drawable.flag_in),
        Language("sr", "Serbian", R.drawable.flag_rs),
        Language("sd", "Sindhi", R.drawable.flag_pk),
        Language("si", "Sinhalese", R.drawable.flag_lk),
        Language("sk", "Slovak", R.drawable.flag_sk),
        Language("sl", "Slovenian", R.drawable.flag_si),
        Language("so", "Somali", R.drawable.flag_so),
        Language("az-zb", "South Azerbaijani", R.drawable.flag_ir),
        Language("es", "Spanish", R.drawable.flag_es),
        Language("sp", "Spanish European", R.drawable.flag_es),
        Language("ea", "Spanish Latin American", R.drawable.flag_mx),
        Language("sw", "Swahili", R.drawable.flag_tz),
        Language("sv", "Swedish", R.drawable.flag_se),
        Language("sy", "Syriac", R.drawable.flag_sy),
        Language("tl", "Tagalog", R.drawable.flag_ph),
        Language("ta", "Tamil", R.drawable.flag_in),
        Language("tt", "Tatar", R.drawable.flag_ru),
        Language("te", "Telugu", R.drawable.flag_in),
        Language("tm-td", "Tetum", R.drawable.flag_tl),
        Language("th", "Thai", R.drawable.flag_th),
        Language("tp", "Toki Pona", R.drawable.flag_un),
        Language("tr", "Turkish", R.drawable.flag_tr),
        Language("tk", "Turkmen", R.drawable.flag_tm),
        Language("uk", "Ukrainian", R.drawable.flag_ua),
        Language("ur", "Urdu", R.drawable.flag_pk),
        Language("uz", "Uzbek", R.drawable.flag_uz),
        Language("vi", "Vietnamese", R.drawable.flag_vn),
        Language("cy", "Welsh", R.drawable.flag_gb)
    )
}
