package com.theekshana.strangerwatchapp

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.google.mediapipe.tasks.components.containers.Category
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class WearAudioViewModel(application: Application) : AndroidViewModel(application),
    AudioClassifierHelper.ClassifierListener {

    data class UiState(
        val topLabel: String = "Listening…",
        val topScore: Float = 0f,
        val micRms: Float = 0f,
        val micPeak: Float = 0f,
        val updateCount: Long = 0,
        val error: String? = null,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var helper: AudioClassifierHelper? = null
    private var lowLevelStreak: Int = 0

    fun start() {
        if (helper != null && helper?.isClosed() == false) return
        _uiState.value = UiState(topLabel = "Listening…")
        helper = AudioClassifierHelper(
            context = getApplication(),
            listener = this
        )
    }

    fun stop() {
        helper?.stopAudioClassification()
        helper = null
        _uiState.value = _uiState.value.copy(topLabel = "Paused", topScore = 0f)
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    override fun onError(error: String) {
        _uiState.value = _uiState.value.copy(error = error)
    }

    override fun onAudioLevel(rms: Float, peak: Float) {
        android.util.Log.v("WearAudioViewModel", "Audio Level - RMS: $rms, Peak: $peak")
        val low = rms < MIC_LOW_RMS && peak < MIC_LOW_PEAK
        lowLevelStreak = if (low) lowLevelStreak + 1 else 0
        val error =
            if (lowLevelStreak >= MIC_LOW_STREAK_LIMIT) MIC_LOW_MESSAGE else _uiState.value.error
        _uiState.value = _uiState.value.copy(
            micRms = rms,
            micPeak = peak,
            error = error
        )
    }

    override fun onResult(resultBundle: AudioClassifierHelper.ResultBundle) {
        val categories = extractCategories(resultBundle)
        // Log top 3 raw results
        val top3 = categories.sortedByDescending { it.score() }.take(3)
        android.util.Log.d("WearAudioViewModel", "Raw Top 3: ${top3.joinToString { "${it.categoryName()}=${it.score()}" }}")

        val chosen = chooseTopCategory(categories)
        android.util.Log.d("WearAudioViewModel", "Result: ${chosen?.categoryName()} ${chosen?.score()}")
        val nextCount = _uiState.value.updateCount + 1
        _uiState.value = UiState(
            topLabel = chosen?.categoryName() ?: "Listening…",
            topScore = chosen?.score() ?: 0f,
            micRms = _uiState.value.micRms,
            micPeak = _uiState.value.micPeak,
            updateCount = nextCount,
            error = _uiState.value.error
        )
    }

    private fun extractCategories(resultBundle: AudioClassifierHelper.ResultBundle): List<Category> {
        val result = resultBundle.results.firstOrNull() ?: return emptyList()
        val classificationResult = result.classificationResults().firstOrNull() ?: return emptyList()
        val classification = classificationResult.classifications()?.firstOrNull() ?: return emptyList()
        return classification.categories() ?: emptyList()
    }

    private fun chooseTopCategory(categories: List<Category>): Category? {
        if (categories.isEmpty()) return null
        val sorted = categories.sortedByDescending { it.score() }
        val best = sorted.firstOrNull() ?: return null
        if (!isSilence(best)) return best

        val bestNonSilence = sorted.firstOrNull { !isSilence(it) } ?: return best
        val bestScore = best.score()
        val altScore = bestNonSilence.score()
        return if (altScore >= NON_SILENCE_MIN_SCORE && (bestScore - altScore) <= SILENCE_MARGIN) {
            bestNonSilence
        } else {
            best
        }
    }

    private fun isSilence(category: Category): Boolean {
        val name = category.categoryName()
        return name.equals("silence", ignoreCase = true) || name.equals("silent", ignoreCase = true)
    }

    companion object {
        private const val NON_SILENCE_MIN_SCORE = 0.08f
        private const val SILENCE_MARGIN = 0.15f
        private const val MIC_LOW_RMS = 0.002f
        private const val MIC_LOW_PEAK = 0.01f
        private const val MIC_LOW_STREAK_LIMIT = 20
        private const val MIC_LOW_MESSAGE =
            "Mic level is near zero. If you're on an emulator, mic input may be unavailable."
    }
}

