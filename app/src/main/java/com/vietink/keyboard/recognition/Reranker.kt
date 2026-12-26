package com.vietink.keyboard.recognition

import kotlin.math.min

class VietnameseCandidateReranker(
    private val languageModel: VietnameseLanguageModel,
    private val toneStyle: TonePlacementStyle = TonePlacementStyle.OLD
) {
    data class RankedCandidate(
        val text: String,
        val compositeScore: Float,
        val orthographyPenalty: Float,
        val hasContextSupport: Boolean = false
    )

    /** Chấm điểm nội bộ MỘT pass. */
    fun rerank(raw: List<Candidate>, rawPreContext: String, maxResults: Int): List<RankedCandidate> {
        val unique = LinkedHashMap<String, Float?>()
        for (c in raw) {
            val text = ToneCanonicalizer.apply(c.text, toneStyle).trim()
            if (text.isNotEmpty() && text !in unique) unique[text] = c.score
        }
        val items = unique.entries.toList()
        val scores = items.mapNotNull { it.value?.takeIf { s -> s.isFinite() } }
        val aligned = scores.size == items.size && scores.zipWithNext().all { (a, b) -> a <= b }
        val previous = VietnameseContextProcessor.extractLastCompleteWord(rawPreContext)
        val expectsCap = VietnameseContextProcessor.expectsSentenceCapitalization(rawPreContext)

        return items.mapIndexed { rank, (text, mlScore) ->
            var score = -RANK_STEP * rank
            if (aligned && mlScore != null) score -= 0.22f * (mlScore - scores.first()).coerceIn(0f, 4f)

            val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            var worst = 0f
            var unigram = 0f
            words.forEach { w ->
                var penalty = VietnameseSyllableValidator.orthographyPenalty(w)
                // Viết hoa giữa câu nhiều khả năng là tên riêng: giảm phạt.
                if (!expectsCap && w.first().isUpperCase()) penalty *= 0.25f
                worst = min(worst, penalty)
                unigram += languageModel.unigramScore(clean(w))
            }
            val lowered = listOfNotNull(previous) + words.map { clean(it) }
            val pairs = lowered.zipWithNext()
            val bigram = if (pairs.isEmpty()) 0f else {
                pairs.sumOf { (a, b) -> languageModel.bigramScore(a, b).toDouble() }.toFloat() / pairs.size
            }
            // Trung bình theo số từ + chặn trần: ngữ cảnh chỉ phân xử ca mơ hồ.
            val bonus = min(LM_CAP, unigram / words.size * 0.25f + bigram * 0.3f)
            score += worst + bonus

            val lower = text.lowercase(VI_LOCALE)
            val capitalized = text.replaceFirstChar { it.titlecase(VI_LOCALE) }
            // Chỉ phân xử hoa/thường với chữ cái có hai dạng gần giống hệt (c/C, o/O...).
            val sameShape = lower.first() in SAME_SHAPE
            if (!sameShape) {
                // L/l, Đ/đ, A/a... khác hình rõ: tôn trọng nét người dùng viết.
            } else if (!expectsCap && text != lower && text == lower.replaceFirstChar { it.titlecase(VI_LOCALE) } && lower in unique) {
                score -= 0.2f
            } else if (expectsCap && text != capitalized && capitalized in unique) {
                score -= 0.2f
            }
            RankedCandidate(text, score, worst, bigram > 0f)
        }.sortedByDescending { it.compositeScore }.take(maxResults)
    }

    /** Gộp hai pass đã xếp hạng bằng Reciprocal Rank Fusion; không so điểm thô giữa pass. */
    fun fuse(a: List<RankedCandidate>, b: List<RankedCandidate>, maxResults: Int): List<RankedCandidate> {
        val fused = LinkedHashMap<String, RankedCandidate>()
        for (pass in listOf(a, b)) {
            val top = pass.firstOrNull() ?: continue
            var weight = if (top.orthographyPenalty < SUSPICIOUS_PENALTY) 0.5f else 1f
            if (top.hasContextSupport) weight += 0.2f
            pass.forEachIndexed { rank, c ->
                val add = weight / (RRF_K + rank + 1)
                val old = fused[c.text]
                fused[c.text] = if (old == null) {
                    c.copy(compositeScore = add + c.orthographyPenalty * 0.05f)
                } else {
                    old.copy(compositeScore = old.compositeScore + add)
                }
            }
        }
        return fused.values.sortedByDescending { it.compositeScore }.take(maxResults)
    }

    fun isSuspicious(ranked: List<RankedCandidate>, inkIsSmall: Boolean, strokeCount: Int): Boolean {
        val top = ranked.firstOrNull() ?: return true
        return top.orthographyPenalty < SUSPICIOUS_PENALTY ||
            (top.text.length == 1 && (inkIsSmall || strokeCount >= 3))
    }

    private fun clean(w: String) = w.trim { !it.isLetterOrDigit() }.lowercase(VI_LOCALE)

    private companion object {
        const val RANK_STEP = 0.18f
        const val LM_CAP = 0.35f
        const val RRF_K = 10f
        const val SUSPICIOUS_PENALTY = -0.5f
        const val SAME_SHAPE = "coôơpsuưvx"
    }
}
