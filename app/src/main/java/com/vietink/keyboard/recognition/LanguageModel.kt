package com.vietink.keyboard.recognition

import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.ln

/** Điểm trong khoảng 0..1. Tham số là chữ thường NFC. */
interface VietnameseLanguageModel {
    fun unigramScore(wordLowerNfc: String): Float
    fun bigramScore(prevWordLowerNfc: String, currentWordLowerNfc: String): Float
}

/**
 * Fallback MỒI: vài chục từ và khoảng 30 cặp thông dụng, chỉ đủ phân xử vài trường hợp.
 * Đây KHÔNG phải mô hình ngôn ngữ.
 */
class DefaultVietnameseLanguageModel : VietnameseLanguageModel {
    private val words = ("và là của có không được cho trong với một người này đó tôi bạn mình anh chị em " +
        "hôm nay mai đã đang sẽ rất quá nhưng vì nên khi nếu đến đi về làm nói biết thấy muốn cần " +
        "cảm cám ơn xin chào nhà việc học chơi ăn uống yêu thích đẹp tốt nhanh chậm nhỏ to").split(' ').toSet()

    private val pairs = ("cảm ơn|cám ơn|xin chào|không có|không thể|được rồi|như thế|có thể|hôm nay|ngày mai|" +
        "buổi sáng|buổi tối|tạm biệt|chúc mừng|bạn ơi|bao nhiêu|ở đâu|thế nào|làm gì|đi học|đi làm|ăn cơm|" +
        "uống nước|rất nhiều|bình thường|việt nam|tiếng việt|công việc|gia đình|điện thoại|bàn phím").split('|').toSet()

    override fun unigramScore(wordLowerNfc: String) = if (wordLowerNfc in words) 0.35f else 0f

    override fun bigramScore(prevWordLowerNfc: String, currentWordLowerNfc: String) =
        if ("$prevWordLowerNfc $currentWordLowerNfc" in pairs) 0.9f else 0f
}

/**
 * Đọc TSV (thường hoặc gzip), nên sắp theo tần suất giảm dần.
 * unigram: từ<TAB>count. bigram: từ1<TAB>từ2<TAB>count hoặc "từ1 từ2"<TAB>count.
 */
class TsvVietnameseLanguageModel private constructor(
    private val unigrams: Map<String, Float>,
    private val bigrams: Map<String, Float>
) : VietnameseLanguageModel {
    override fun unigramScore(wordLowerNfc: String) = unigrams[wordLowerNfc] ?: 0f
    override fun bigramScore(prevWordLowerNfc: String, currentWordLowerNfc: String) =
        bigrams["$prevWordLowerNfc $currentWordLowerNfc"] ?: 0f

    companion object {
        fun load(
            unigramStream: InputStream,
            bigramStream: InputStream,
            maxUnigrams: Int = 20_000,
            maxBigrams: Int = 60_000
        ) = TsvVietnameseLanguageModel(read(unigramStream, maxUnigrams), read(bigramStream, maxBigrams))

        private fun read(input: InputStream, limit: Int): Map<String, Float> {
            val buffered = BufferedInputStream(input)
            buffered.mark(2)
            val gzip = buffered.read() == 0x1f && buffered.read() == 0x8b
            buffered.reset()
            val source = if (gzip) GZIPInputStream(buffered) else buffered
            val counts = HashMap<String, Long>()
            source.bufferedReader(Charsets.UTF_8).use { reader ->
                while (counts.size < limit) {
                    val line = reader.readLine() ?: break
                    val parts = line.trim().split('\t')
                    if (parts.size < 2) continue
                    val count = parts.last().toLongOrNull() ?: continue
                    if (count <= 0) continue
                    val key = VietnameseContextProcessor
                        .normalizeNfc(parts.dropLast(1).joinToString(" ")).lowercase(VI_LOCALE)
                    counts[key] = count
                }
            }
            val top = counts.values.maxOrNull() ?: return emptyMap()
            val denominator = ln(1.0 + top)
            return counts.mapValues { (ln(1.0 + it.value) / denominator).toFloat() }
        }
    }
}
