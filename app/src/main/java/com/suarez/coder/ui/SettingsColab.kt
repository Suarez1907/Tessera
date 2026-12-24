package com.suarez.coder.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.ColabWish
import com.suarez.coder.execution.RunnerColab
import com.suarez.coder.execution.RunnerColab.State
import com.suarez.coder.ui.components.DisclosureSection
import java.util.Locale

/** Google's machines for heavy work: signing in, what is left of the units, and what runs right now. */
@Composable
internal fun ColabPage(
    vm: ChatViewModel,
    /** Goes to the chat, where the wish already stands in the message box. */
    onTryInChat: (String) -> Unit,
) {
    val ctl = vm.colabCtl
    LaunchedEffect(Unit) { ctl.watch() }
    ColabContent(ctl.there, ctl.problem, ctl.isBusy, ctl::wish, onTryInChat)
}

@Composable
internal fun ColabContent(
    /** Null while nothing is known. */
    there: RunnerColab?,
    problem: String?,
    isBusy: Boolean,
    onWish: (ColabWish) -> Unit,
    onTryInChat: (String) -> Unit,
) {
    Text(
        "Google AI Pro üyeliğinle gelen Colab makineleri. Sunucuna ağır gelen işleri Tessera orada çalıştırır, sonucu projene geri alır.",
        style = MaterialTheme.typography.bodyMedium,
        color = coder.muted,
    )
    if (problem != null) Group { Text(problem, style = MaterialTheme.typography.bodyMedium, color = coder.warn) }
    when (there?.state) {
        null -> if (problem == null) Group { Waiting("Sunucuya soruluyor…") }
        State.OFF, State.FAILED -> SignIn(there.problem, isBusy) { onWish(ColabWish.Connect) }
        State.INSTALLING -> Group { Waiting("Sunucuda hazırlanıyor…") }
        State.WAITING -> EnterCode(there, isBusy, onWish)
        State.CHECKING -> Group { Waiting("Google'a soruluyor…") }
        State.ON -> Account(there, isBusy, onWish)
    }
    if (there?.state == State.ON) Wishes(onTryInChat)
    if (there != null) Kinds(there)
}

@Composable
private fun Waiting(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun SignIn(
    problem: String,
    isBusy: Boolean,
    onConnect: () -> Unit,
) {
    Group {
        if (problem.isNotBlank()) Text(problem, style = MaterialTheme.typography.bodyMedium, color = coder.warn)
        Button(onClick = onConnect, enabled = !isBusy) { Text("Google hesabını bağla") }
        Text(
            "Tessera e-posta adresini görür ve Colab'i kullanır. Drive'ına ve Google Cloud'una erişemez. Oturum yalnızca kendi sunucunda saklanır.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
    }
}

@Composable
private fun EnterCode(
    there: RunnerColab,
    isBusy: Boolean,
    onWish: (ColabWish) -> Unit,
) {
    val browser = LocalUriHandler.current
    var code by remember(there.address) { mutableStateOf("") }
    Group {
        Title("1. Google'da izin ver")
        Text(
            "Google AI Pro üyeliğin olan hesabı seç. Giriş Google'ın kendi Colab aracıyla yapılır, bu yüzden sayfada Tessera adı yazmaz.",
            style = MaterialTheme.typography.bodyMedium,
            color = coder.muted,
        )
        Button(onClick = { runCatching { browser.openUri(there.address) } }) { Text("Google sayfasını aç") }
    }
    Group {
        Title("2. Kodu buraya yapıştır")
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.trim() },
            label = { Text("Google'ın verdiği kod") },
            textStyle = Mono.body,
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("colab_code"),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onWish(ColabWish.Enter(code)) }, enabled = code.isNotEmpty() && !isBusy) { Text("Bağla") }
            TextButton(onClick = { onWish(ColabWish.Disconnect) }) { Text("Vazgeç") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Account(
    there: RunnerColab,
    isBusy: Boolean,
    onWish: (ColabWish) -> Unit,
) {
    var isLeaving by remember { mutableStateOf(false) }
    Group {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(there.balance?.let { "${units(it)} birim kaldı" } ?: "Kalan birim bilinmiyor", style = MaterialTheme.typography.titleLarge)
                if (there.email.isNotBlank()) Text(there.email, style = MaterialTheme.typography.bodySmall, color = coder.muted)
            }
            TextButton(onClick = { isLeaving = true }, enabled = !isBusy) { Text("Bağlantıyı kes", color = coder.warn) }
        }
        Text(
            "Tessera bu ay ${units(there.month)} birim kullandı. Kendi açtığın not defterleri de aynı birimlerden harcar.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
    }
    if (there.machines.isNotEmpty()) {
        Group {
            Title("Açık makineler", "Boşta kalan makine 10 dakika sonra kendiliğinden kapanır. Pahalı olanlar iş biter bitmez kapanır.")
            there.machines.forEachIndexed { i, machine ->
                if (i > 0) HorizontalDivider(color = coder.border)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(nameOf(machine.kind), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "${if (machine.isBusy) "Çalışıyor" else "Boşta"} · ${units(machine.units)} birim",
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                        )
                    }
                    TextButton(onClick = { onWish(ColabWish.Stop(machine.name)) }, enabled = !isBusy) { Text("Kapat", color = coder.warn) }
                }
            }
        }
    }
    Group {
        Title("Bir işin harcayabileceği en çok birim", "İş bu sınıra gelince makine kapanır ve Tessera durumu sana yazar.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (limit in LIMITS) {
                FilterChip(selected = there.jobLimit == limit, onClick = { onWish(ColabWish.LimitJobs(limit)) }, label = { Text(units(limit)) })
            }
        }
    }
    if (isLeaving) {
        AlertDialog(
            onDismissRequest = { isLeaving = false },
            title = { Text("Colab bağlantısı kesilsin mi?") },
            text = { Text("Açık makineler kapanır, üzerlerindeki dosyalar silinir ve oturum sunucundan kaldırılır.") },
            confirmButton = {
                TextButton(onClick = {
                    onWish(ColabWish.Disconnect)
                    isLeaving = false
                }) { Text("Kes", color = coder.warn) }
            },
            dismissButton = { TextButton(onClick = { isLeaving = false }) { Text("Vazgeç") } },
        )
    }
}

@Composable
private fun Wishes(onTryInChat: (String) -> Unit) {
    Group {
        Title("Neler yaptırabilirsin")
        for ((label, wish) in WISHES) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).clickable { onTryInChat(wish) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text("Sohbete yaz", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun Kinds(there: RunnerColab) {
    DisclosureSection("Makineler ve saatlik birimleri") {
        for ((kind, rate) in there.rates) {
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(nameOf(kind), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(
                    "${units(rate)} birim" + there.balance?.takeIf { rate > 0 }?.let { " · ${(it / rate).toInt()} saat" }.orEmpty(),
                    style = Plain.small,
                    color = coder.muted,
                )
            }
        }
        Text(
            "Google saatlik birimleri yayımlamıyor. Bunlar kullanıcı ölçümleri; bir makineyi kullandıkça senin hesabındaki gerçek değer yazılır. Hangi makinenin boş olduğu da değişir.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
    }
}

/** As short as it can be said: `187`, `1,2`, `0,08`. */
internal fun units(value: Double): String =
    when {
        value >= 10 || value % 1.0 == 0.0 -> String.format(TURKISH, "%.0f", value)
        value >= 1 -> String.format(TURKISH, "%.1f", value)
        else -> String.format(TURKISH, "%.2f", value)
    }

private fun nameOf(kind: String): String = NAMES[kind] ?: kind

private val TURKISH = Locale.forLanguageTag("tr")
private val LIMITS = listOf(2.0, 5.0, 10.0, 25.0, 50.0)

private val NAMES =
    mapOf(
        "cpu" to "2 çekirdek, 12 GB bellek",
        "cpu-high" to "8 çekirdek, 51 GB bellek",
        "t4" to "T4 ekran kartı, 16 GB",
        "l4" to "L4 ekran kartı, 24 GB",
        "a100" to "A100 ekran kartı, 40 GB",
        "g4" to "G4 ekran kartı, 96 GB",
        "h100" to "H100 ekran kartı, 80 GB",
        "tpu-v5e1" to "TPU v5e, 47 GB bellek",
        "tpu-v6e1" to "TPU v6e, 172 GB bellek",
    )

private val WISHES =
    listOf(
        "Testleri büyük makinede koş" to "Projenin bütün testlerini Colab'deki cpu-high makinesinde koş, süresini ve sonucu yaz.",
        "Model eğit veya ince ayar yap" to "Colab'de bir T4 ile şu veriyle küçük bir model eğit, sonucu ölç ve modeli projeye al: ",
        "Ses kaydını yazıya dök" to "Colab'de bir T4 ile Whisper kullanarak şu ses kaydını yazıya dök: ",
        "Görsel üret" to "Colab'de bir L4 ile açık bir görsel modeli çalıştır ve şunun görselini üret: ",
        "Büyük veriyi incele" to "Şu veri kümesini Colab'deki cpu-high makinesine indir, incele ve özetini grafiklerle projeye al: ",
    )
