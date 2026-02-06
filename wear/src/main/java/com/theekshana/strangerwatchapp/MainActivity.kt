package com.theekshana.strangerwatchapp

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.theekshana.strangerwatchapp.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val viewModel: WearAudioViewModel by viewModels()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            updateUiForPermission(granted)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (BuildConfig.DEBUG) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.grantPermissionButton.setOnClickListener {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        updateUiForPermission(checkAudioPermission())

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    binding.topLabel.text = state.topLabel
                    binding.topScore.text = "${(state.topScore * 100).toInt()}%"
                    binding.scoreProgress.progress = (state.topScore * 100).toInt().coerceIn(0, 100)
                    binding.micLevelText.text =
                        "Mic: ${(state.micRms * 100).toInt()}% / ${(state.micPeak * 100).toInt()}%"
                    binding.updateCountText.text = "Updates: ${state.updateCount}"
                    binding.errorText.text = state.error.orEmpty()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (checkAudioPermission()) {
            viewModel.start()
        }
    }

    override fun onStop() {
        viewModel.stop()
        super.onStop()
    }

    private fun checkAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun updateUiForPermission(hasPermission: Boolean) {
        binding.permissionGroup.visibility = if (hasPermission) android.view.View.GONE else android.view.View.VISIBLE
        binding.resultsGroup.visibility = if (hasPermission) android.view.View.VISIBLE else android.view.View.GONE
        if (hasPermission) {
            viewModel.start()
        } else {
            viewModel.stop()
        }
    }
}

