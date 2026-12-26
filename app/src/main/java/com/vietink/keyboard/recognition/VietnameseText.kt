package com.vietink.keyboard.recognition

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

val VI_LOCALE: Locale = Locale.forLanguageTag("vi-VN")

private fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)
private fun nfd(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD)

/** Huyền, sắc, hỏi, ngã, nặng (dạng combining). */
private const val TONE_MARKS = "\u0300\u0301\u0309\u0303\u0323"

private fun isAnySpace(c: Char) = c.isWhitespace() || Character.isSpaceChar(c)

object VietnameseContextProcessor {
    private const val BREAKS = ".!?:;,…"

    fun normalizeNfc(text: String): String = nfc(text)

    /** Tối đa maxUnits đơn vị UTF-16, không chẻ grapheme và không cắt giữa từ. */
    fun extractSafePreContext(raw: String, maxUnits: Int = 20): String {
        if (raw.isEmpty() || maxUnits <= 0) return ""
        val text = nfc(raw).map { if (isAnySpace(it)) ' ' else it }.joinToString("")
            .replace(Regex(" {2,}"), " ")
        if (text.isBlank()) return ""
        if (text.length <= maxUnits) return text
        val breaker = BreakIterator.getCharacterInstance(VI_LOCALE)
        breaker.setText(text)
        var start = text.length - maxUnits
        while (start < text.length && (!breaker.isBoundary(start) || joinsPrevious(text, start))) start++
        if (start >= text.length) return ""
        if (text[start - 1].isLetterOrDigit() && text[start].isLetterOrDigit()) {
            val space = text.indexOf(' ', start)
            if (space < 0) return ""
            start = space + 1
        }
        return text.substring(start).trimStart()
    }

    private fun joinsPrevious(s: String, i: Int): Boolean {
        val c = s[i]
        if (c.isLowSurrogate() || c == '\u200D' || c == '\uFE0F') return true
        if (i > 0 && s[i - 1] == '\u200D') return true
        // Bổ trợ màu da U+1F3FB..U+1F3FF
        return Character.codePointAt(s, i) in 0x1F3FB..0x1F3FF
    }

    /** Từ đã hoàn chỉnh ngay trước con trỏ; null nếu bị ngắt bởi dấu câu hoặc xuống dòng. */
    fun extractLastCompleteWord(rawPreContext: String): String? {
        val text = nfc(rawPreContext)
        if (text.isEmpty() || !isAnySpace(text.last())) return null
        var end = text.length
        while (end > 0 && isAnySpace(text[end - 1])) {
            if (text[end - 1] == '\n' || text[end - 1] == '\r') return null
            end--
        }
        if (end == 0 || text[end - 1] in BREAKS) return null
        var start = end
        while (start > 0 && !isAnySpace(text[start - 1]) && text[start - 1] !in BREAKS) start--
        val token = text.substring(start, end).trim { !it.isLetterOrDigit() }
        return token.takeIf { it.isNotEmpty() }?.lowercase(VI_LOCALE)
    }

    fun expectsSentenceCapitalization(rawPreContext: String): Boolean {
        var end = rawPreContext.length
        while (end > 0 && isAnySpace(rawPreContext[end - 1])) {
            if (rawPreContext[end - 1] == '\n') return true
            end--
        }
        return end == 0 || rawPreContext[end - 1] in ".!?…"
    }
}

/** OLD: hòa, thủy, khỏe. NEW: hoà, thuỷ, khoẻ. */
enum class TonePlacementStyle { OLD, NEW }

object ToneCanonicalizer {
    private val word = Regex("\\p{L}+")

    fun apply(text: String, style: TonePlacementStyle): String =
        word.replace(nfc(text)) { canonicalWord(it.value, style) }

    private fun canonicalWord(w: String, style: TonePlacementStyle): String {
        val d = nfd(w)
        val tones = d.filter { it in TONE_MARKS }
        if (tones.length != 1) return w
        val base = nfc(d.filterNot { it in TONE_MARKS })
        val lower = base.lowercase(VI_LOCALE)
        val ambiguous = lower.endsWith("oa") || lower.endsWith("oe") ||
            (lower.endsWith("uy") && !lower.endsWith("quy"))
        if (!ambiguous) return w
        val i = if (style == TonePlacementStyle.OLD) base.length - 2 else base.length - 1
        return base.substring(0, i) + nfc(base[i].toString() + tones) + base.substring(i + 1)
    }
}

object VietnameseSyllableValidator {
    private val ONSETS = listOf(
        "", "b", "c", "ch", "d", "đ", "g", "gh", "gi", "h", "k", "kh", "l", "m", "n", "ng", "ngh",
        "nh", "p", "ph", "qu", "r", "s", "t", "th", "tr", "v", "x"
    )

    /** Danh sách vần (âm đệm + âm chính + âm cuối) hợp lệ. */
    private val RIMES: Set<String> = (
        "a ac ach ai am an ang anh ao ap at au ay ăc ăm ăn ăng ăp ăt âc âm ân âng âp ât âu ây " +
        "e ec em en eng eo ep et ê êch êm ên ênh êp êt êu i ia ich im in inh ip it iu " +
        "iêc iêm iên iêng iêp iêt iêu o oc oi om on ong op ot ooc oong " +
        "oa oac oach oai oam oan oang oanh oao oap oat oay oăc oăm oăn oăng oăt oe oem oen oeo oet " +
        "ô ôc ôi ôm ôn ông ôp ôt ơ ơi ơm ơn ơp ơt u ua uc ui um un ung up ut " +
        "uân uâng uât uây uê uêch uênh uôc uôi uôm uôn uông uôt uơ " +
        "uy uya uych uyên uyêt uynh uyn uyp uyt uyu ư ưa ưc ưi ưm ưn ưng ưt ưu " +
        "ươc ươi ươm ươn ương ươp ươt ươu y yêm yên yêng yêt yêu"
        ).split(' ').toSet()

    /** Vần chỉ xuất hiện sau "qu" (chữ u đã thuộc âm đầu). */
    private val AFTER_QU_ONLY = setOf("ya", "ych", "ynh", "yn", "yp", "yt", "yu")

    private val ABBREVIATIONS = setOf("đ", "đh", "đk", "đn", "đb", "đc", "đt", "đvt", "tp.hcm", "tp.hn", "đ/c")
    private val PROPER_NAMES = setOf("đắk", "đăk", "lắk", "krông", "pắc", "búk", "kạn", "pưh", "chư", "m'nông", "k'ho", "pơr")

    /** Đúng cấu trúc âm tiết (kể cả từ không dấu). */
    fun isValidSyllable(syllable: String): Boolean {
        val d = nfd(syllable.lowercase(VI_LOCALE))
        val tones = d.filter { it in TONE_MARKS }
        if (tones.length > 1) return false
        val base = nfc(d.filterNot { it in TONE_MARKS })
        val structures = ONSETS.filter { base.startsWith(it) }
            .map { it to base.substring(it.length) }
            .filter { (onset, rime) -> legal(onset, rime) }
        if (structures.isEmpty()) return false
        val stop = base.endsWith("p") || base.endsWith("t") || base.endsWith("c") || base.endsWith("ch")
        // \u0301 sắc, \u0323 nặng
        return !stop || tones == "\u0301" || tones == "\u0323"
    }

    private fun legal(onset: String, rime: String): Boolean {
        if (rime.isEmpty()) return false
        if (!(rime in RIMES || (onset == "qu" && rime in AFTER_QU_ONLY))) return false
        val first = rime[0]
        if (onset == "qu" && first in "uưo") return false
        if (onset == "gi" && first == 'i') return false
        if (rime.startsWith("iê") && onset.isEmpty()) return false
        if (rime.startsWith("yê") && onset != "" && onset != "qu") return false
        if (rime == "y" && onset !in setOf("", "h", "k", "l", "m", "qu", "s", "t", "v")) return false
        return when (onset) {
            "c" -> first !in "eêiy" && !rime.startsWith("oa") && !rime.startsWith("oă") && !rime.startsWith("oe")
            "ng" -> first !in "eêiy"
            "g" -> first !in "eêy"
            "k" -> first in "eêiy"
            "gh", "ngh" -> first in "eêi"
            else -> true
        }
    }

    /** 0 = không phạt. Token ASCII/URL/số/viết tắt/địa danh được miễn. */
    fun orthographyPenalty(rawToken: String): Float {
        val token = nfc(rawToken).trim { !it.isLetterOrDigit() }
        if (token.isEmpty()) return 0f
        val lower = token.lowercase(VI_LOCALE)
        if (lower in ABBREVIATIONS || lower in PROPER_NAMES) return 0f
        if (lower.any { it.isDigit() || it == '@' || it == '/' || it == '.' }) return 0f
        if ('-' in lower) {
            return lower.split('-').filter { it.isNotEmpty() }
                .minOfOrNull { orthographyPenalty(it) } ?: 0f
        }
        val d = nfd(lower)
        val vietnamese = 'đ' in lower || d.any { it in TONE_MARKS || it in "\u0302\u0306\u031B" }
        if (!vietnamese) return 0f
        if (d.count { it in TONE_MARKS } > 1) return -1.2f
        return if (isValidSyllable(lower)) 0f else -0.9f
    }
}

/** Khoảng trắng kiểu "chèn trước": từ tự thêm space phía trước, dấu câu tự dính vào từ. */
object SmartSpacing {
    data class Edit(val deleteBefore: Int, val text: String)

    private val CLOSING = setOf(".", ",", ";", ":", "!", "?", "…", ")", "]", "}", "”", "%")

    fun edit(before: String, word: String): Edit {
        val trailing = before.length - before.trimEnd(' ').length
        if (word in CLOSING) return Edit(trailing, word)
        if (word == "-") return Edit(0, word)
        if ((word == "\"" || word == "'") && before.count { it == word[0] } % 2 == 1) {
            return Edit(trailing, word)
        }
        val last = before.lastOrNull() ?: return Edit(0, word)
        val numberContinues = word.first().isDigit() && last in ".,:" &&
            before.length > 1 && before[before.length - 2].isDigit()
        val openQuote = (last == '"' || last == '\'') && before.count { it == last } % 2 == 1
        val noSpace = isAnySpace(last) || last in "([{“-/" || openQuote || numberContinues
        return Edit(0, if (noSpace) word else " $word")
    }
}
