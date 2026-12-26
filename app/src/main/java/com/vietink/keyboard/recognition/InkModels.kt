package com.vietink.keyboard.recognition

sealed interface ModelState {
    data object Idle : ModelState
    data object Downloading : ModelState
    data object Ready : ModelState
    data class Error(val message: String) : ModelState
}

data class InkPoint(val x: Float, val y: Float, val t: Long)
data class InkStrokeData(val points: List<InkPoint>)

/** Ứng viên thô, độc lập ML Kit. score: càng thấp càng tốt, chỉ so được TRONG cùng một pass. */
data class Candidate(val text: String, val score: Float? = null)

data class RecognitionOutput(
    val bestText: String,
    val candidates: List<String>,
    val isFinal: Boolean,
    val commitId: Long = 0L,
    val usedRescuePass: Boolean = false
)
