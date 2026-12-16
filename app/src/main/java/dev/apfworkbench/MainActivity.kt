package dev.apfworkbench

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val vm: ApfViewModel by viewModels()

    private val legacyPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.refreshAccess()
    }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try {
                startActivity(i)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPerm.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.refreshAccess()
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Root(vm) { requestAccess() } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshAccess()
    }
}

private fun fmt(n: Long): String = when {
    n >= 1L shl 20 -> "%.1f MB".format(n / 1048576.0)
    n >= 1L shl 10 -> "%.1f KB".format(n / 1024.0)
    else -> "$n B"
}

@Composable
private fun Root(vm: ApfViewModel, requestAccess: () -> Unit) {
    BackHandler(enabled = vm.archive != null && !vm.busy) { vm.close() }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Column(Modifier.weight(1f)) {
            when {
                !vm.hasAccess -> AccessScreen(requestAccess)
                vm.archive == null -> HomeScreen(vm)
                else -> ArchiveScreen(vm)
            }
        }
        if (vm.busy) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Text(vm.status.ifEmpty { "Memproses…" }, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(progress = { vm.progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }

    vm.selected?.let { e ->
        AlertDialog(
            onDismissRequest = { vm.selected = null },
            title = { Text(e.shortName, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    Text(e.name, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "Ukuran asli ${fmt(e.usize)}, tersimpan ${fmt(e.csize)} (${e.flagLabel})",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    if (TextureIo.isTextureName(e.name)) {
                        TextButton(enabled = !vm.busy, onClick = { vm.extract(listOf(e)); vm.selected = null }) {
                            Text("Ekstrak jadi PNG")
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.selected = null }) { Text("Tutup") } },
        )
    }

    vm.message?.let { m ->
        AlertDialog(
            onDismissRequest = { vm.message = null },
            text = { Text(m) },
            confirmButton = { TextButton(onClick = { vm.message = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun AccessScreen(requestAccess: () -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("APF Workbench", style = MaterialTheme.typography.titleLarge)
        Text(
            "Aplikasi ini memakai folder ApfWorkbench di penyimpanan internal. " +
                "Beri izin akses file agar folder bisa dibuat dan dibaca.",
        )
        Button(onClick = requestAccess) { Text("Beri akses penyimpanan") }
        Text("Setelah mengizinkan, kembali ke aplikasi ini.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun HomeScreen(vm: ApfViewModel) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("APF Workbench", style = MaterialTheme.typography.titleLarge)
        Text("1. Salin file .apf ke folder:")
        Text(vm.inputDir.path, style = MaterialTheme.typography.bodyMedium)
        Text("2. Ketuk file di bawah untuk membukanya.")
        OutlinedButton(onClick = vm::refreshFiles) { Text("Muat ulang daftar") }
        if (vm.files.isEmpty()) {
            Text("Belum ada file .apf di folder input.", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(vm.files, key = { it.path }) { f ->
                Column(Modifier.fillMaxWidth().clickable(enabled = !vm.busy) { vm.open(f) }.padding(vertical = 12.dp)) {
                    Text(f.name, style = MaterialTheme.typography.bodyLarge)
                    Text(fmt(f.length()), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun ArchiveScreen(vm: ApfViewModel) {
    val a = vm.archive ?: return
    val list = remember(a, vm.query, vm.onlyTextures) {
        a.entries.filter {
            (!vm.onlyTextures || TextureIo.isTextureName(it.name)) &&
                (vm.query.isBlank() || it.name.contains(vm.query, ignoreCase = true))
        }
    }
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(vm.apfName + ".apf", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            TextButton(enabled = !vm.busy, onClick = { vm.close() }) { Text("Tutup") }
        }
        Text("Folder PNG: ${vm.texturesDir.path}", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(
            value = vm.query,
            onValueChange = { vm.query = it },
            label = { Text("Cari (${list.size} dari ${a.entries.size})") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = vm.onlyTextures, onCheckedChange = { vm.onlyTextures = it })
            Text("  Hanya tekstur")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = vm.storedMode, onCheckedChange = { vm.storedMode = it })
            Text("  Tanpa kompresi (tes)")
        }
        TextButton(onClick = { vm.h8Mode = (vm.h8Mode + 1) % 3 }) {
            Text("Hash header 0x08: " + listOf("asli (default)", "nol", "FNV direktori")[vm.h8Mode])
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !vm.busy && list.isNotEmpty(), onClick = { vm.extract(list) }, modifier = Modifier.weight(1f)) {
                Text("Ekstrak ${list.size} ke PNG")
            }
            Button(enabled = !vm.busy, onClick = { vm.repack() }, modifier = Modifier.weight(1f)) { Text("Repack") }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.name }) { e ->
                Column(Modifier.fillMaxWidth().clickable { vm.selected = e }.padding(vertical = 8.dp)) {
                    Text(e.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${fmt(e.usize)}  •  ${e.flagLabel}", style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
            }
        }
    }
}
