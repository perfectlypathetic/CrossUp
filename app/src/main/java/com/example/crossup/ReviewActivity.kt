package com.example.crossup

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.example.crossup.ui.ReviewScreen
import com.example.crossup.ui.ReviewViewModel
import com.example.crossup.ui.theme.CrossUpTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * Onay ekranı: bulmaca bitince (veya yarım kalınca) yeni bulunan kelimeleri gösterir.
 * Compose + ViewModel + edge-to-edge mimarisiyle yazılmıştır.
 */
@AndroidEntryPoint
class ReviewActivity : ComponentActivity() {
    companion object {
        const val EXTRA_FROM_LEARN = "from_learn"
    }

    private val vm: ReviewViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        GameLog.init(this)
        vm.setSessionId(
            intent?.getStringExtra("sid"),
            intent?.getBooleanExtra(EXTRA_FROM_LEARN, false) ?: false
        )

        setContent {
            CrossUpTheme {
                val state by vm.uiState.collectAsState()
                LaunchedEffect(Unit) {
                    vm.toasts.collect { msg ->
                        Toast.makeText(this@ReviewActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
                LaunchedEffect(Unit) {
                    vm.closeScreen.collect {
                        finish()
                    }
                }
                ReviewScreen(
                    state = state,
                    onTextChange = vm::updateText,
                    onCheckedChange = vm::updateChecked,
                    onSuggestionClick = vm::selectSuggestion,
                    onSetAllAutoChecked = vm::setAllAutoChecked,
                    onPrevSession = vm::prevSession,
                    onNextSession = vm::nextSession,
                    onOpenShot = vm::openShot,
                    onCloseShot = vm::closeShot,
                    onSave = vm::saveClicked,
                    onFinish = vm::finishClicked,
                    onClose = {
                        GameLog.i("Review", "onay ekranı kapatıldı (taslaklar korundu)")
                        vm.persistDrafts()
                        finish()
                    },
                    onConfirmDiscard = vm::confirmDiscardAndFinish,
                    onDismissConfirmDiscard = vm::dismissConfirmDiscard
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        vm.setSessionId(
            intent.getStringExtra("sid"),
            intent.getBooleanExtra(EXTRA_FROM_LEARN, false)
        )
    }

    override fun onResume() {
        super.onResume()
        vm.reloadIfChanged()
    }

    override fun onPause() {
        vm.persistDrafts()
        super.onPause()
    }
}
