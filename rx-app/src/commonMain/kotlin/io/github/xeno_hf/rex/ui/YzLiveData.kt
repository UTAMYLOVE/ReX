package io.github.xeno_hf.rex.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xeno_hf.rex.Target
import io.github.xeno_hf.rex.res.R

/**
 * 夜櫻「即時數據」：ReX 原本的波形（[ScopeScreen]）和全部通道（[ChannelsScreen]），套夜櫻的頂列與按鈕；
 * 顏色跟著設定裡選的主題（櫻色／紅白黑戰鬥）。連 ECU 或重播紀錄時都能看。
 */
@Composable
internal fun YzLiveData(onBack: () -> Unit) {
    val repo = LocalRepo.current
    val target by repo.target.collectAsState()
    var channels by rememberSaveable { mutableStateOf(false) }
    YzBack { onBack() }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            YzBackHeader(stringResource(R.string.live_title), onBack)
            if (target is Target.Demo) Text(stringResource(R.string.live_replaying), color = Yz.rose, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                YzButton(stringResource(R.string.tab_scope), primary = !channels) { channels = false }
                YzButton(stringResource(R.string.tab_channels), primary = channels) { channels = true }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { if (channels) ChannelsScreen() else ScopeScreen() }
    }
}

/** 監控分頁左上角的小鈕：打開即時數據。 */
@Composable
internal fun YzLiveDataButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.padding(10.dp).background(RxColors.card.copy(alpha = .85f), SlantShape).border(1.dp, Yz.rose, SlantShape)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("≡ " + stringResource(R.string.live_button), color = RxColors.text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}
