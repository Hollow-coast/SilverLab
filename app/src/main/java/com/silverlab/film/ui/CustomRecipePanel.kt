package com.silverlab.film.ui

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.silverlab.film.engine.DevelopmentSettings
import com.silverlab.film.storage.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.UUID

private val amber = Color(0xFFE88D4F)
private val swatches = listOf("#E88D4F", "#E6C45C", "#76B58B", "#75ADCA", "#AF8FD4", "#CE7B88")
private fun tint(s: String) = Color(android.graphics.Color.parseColor(s))
private fun t(en: String, ru: String) = AppStrings.tr(en, ru)

@Composable
internal fun MyRecipesButton(click: () -> Unit, active: Boolean) {
    OutlinedButton(onClick = click, shape = RoundedCornerShape(10.dp)) {
        Text((if (active) "✓ " else "") + t("My recipes", "Мои рецепты"), color = amber, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun problem(e: Exception): String = when ((e as? RecipeProblem)?.kind) {
    RecipeProblem.Kind.VERSION -> t("Unsupported version.", "Версия рецепта не поддерживается.")
    RecipeProblem.Kind.CATALOGUE -> t("Unknown film, scanner, format or LUT.", "Неизвестная плёнка, сканер, формат или LUT.")
    RecipeProblem.Kind.DUPLICATE -> t("Conflicting recipe ID. Nothing replaced.", "Другой рецепт имеет этот ID. Ничего не заменено.")
    RecipeProblem.Kind.FULL -> t("Recipe library full (128).", "Библиотека заполнена (128).")
    RecipeProblem.Kind.NAME -> t("Enter a name of 1–64 visible characters.", "Введите название от 1 до 64 видимых символов.")
    RecipeProblem.Kind.TOO_LARGE -> t("File exceeds 16 KiB.", "Файл больше 16 КиБ.")
    else -> if (e is IOException || e is SecurityException) t("Cannot read or write file.", "Не удалось прочитать или записать файл.")
        else t("Invalid recipe or unavailable action.", "Некорректный рецепт или действие недоступно.")
}

@Composable
internal fun CustomRecipePanel(store: CustomRecipeStore, current: DevelopmentSettings, activeId: String?,
    onApply: (CustomRecipe) -> Unit, onChanged: (String, String?) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var records by remember { mutableStateOf(emptyList<CustomRecipe>()) }
    var unreadable by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    var editor by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var color by rememberSaveable { mutableStateOf(swatches.first()) }
    var chosenId by rememberSaveable { mutableStateOf(activeId) }
    suspend fun reload() {
        val list = withContext(Dispatchers.IO) { store.inventory() }
        records = list.recipes; unreadable = list.unavailable; ready = true
    }
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true; notice = null
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = problem(e) } finally { busy = false }
        }
    }
    LaunchedEffect(store) {
        try { reload() } catch (e: CancellationException) { throw e } catch (e: Exception) { notice = problem(e) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            val r = withContext(Dispatchers.IO) {
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("No input stream")
                input.use(store::import)
            }
            reload(); chosenId = r.id; notice = t("Imported.", "Рецепт импортирован.")
        }
    }
    fun share(r: CustomRecipe) = perform {
        val uri = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "shared_recipes")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create export")
            val now = System.currentTimeMillis()
            dir.listFiles()?.filter { it.isFile && now - it.lastModified() > 7L * 24 * 3600000L }?.forEach { it.delete() }
            val file = File(dir, "SilverLab-" + UUID.randomUUID() + ".slrecipe")
            file.writeText(store.codec.encode(r), Charsets.UTF_8)
            FileProvider.getUriForFile(context, context.packageName + ".recipefiles", file, RecipeCodec.exportDisplayName(r.name))
        }
        val intent = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("SilverLab recipe", uri)
        context.startActivity(Intent.createChooser(intent, t("Share recipe", "Поделиться рецептом")))
    }
    val chosen = records.firstOrNull { it.id == chosenId }
    val deleteTarget = records.firstOrNull { it.id == deleting }
    val dismiss = { if (!busy) { if (editor != null || deleting != null) { editor = null; deleting = null; notice = null } else onClose() } }
    AlertDialog(
        onDismissRequest = dismiss, containerColor = Color(0xFF17171C), titleContentColor = Color.White, textContentColor = Color.White,
        title = { Text(when {
            editor == "+" -> t("Save current recipe", "Сохранить текущий рецепт")
            editor != null -> t("Edit recipe", "Изменить рецепт")
            deleting != null -> t("Delete recipe?", "Удалить рецепт?")
            else -> t("My recipes", "Мои рецепты")
        }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (editor != null) {
                    OutlinedTextField(value = name, onValueChange = { if (it.length <= RecipeCodec.MAX_NAME) name = it }, singleLine = true,
                        label = { Text(t("Name", "Название")) }, modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            focusedLabelColor = amber, unfocusedLabelColor = Color.LightGray))
                    Text(t("Roll color", "Цвет катушки"), color = Color.LightGray)
                    Row(Modifier.fillMaxWidth()) {
                        swatches.forEach { swatch ->
                            Box(Modifier.weight(1f).height(44.dp).clickable { color = swatch }
                                .semantics { contentDescription = swatch; selected = color == swatch }, contentAlignment = Alignment.Center) {
                                Box(Modifier.size(24.dp).clip(CircleShape).background(tint(swatch))
                                    .border(2.dp, if (color == swatch) Color.White else Color.Transparent, CircleShape))
                            }
                        }
                    }
                } else if (deleting != null) {
                    Text(deleteTarget?.name ?: "", color = amber)
                    Text(t("Only this preset will be removed. Photos are unchanged.", "Удалится только рецепт. Фотографии не изменятся."))
                } else {
                    Text(current.stock.name + " · " + current.scanner.name, color = Color.LightGray, fontSize = 12.sp)
                    Row {
                        TextButton(enabled = ready && !busy, onClick = { name = ""; color = swatches.first(); editor = "+"; notice = null }) {
                            Text(t("+ Save current", "+ Сохранить"), color = amber)
                        }
                        TextButton(enabled = ready && !busy, onClick = {
                            try { picker.launch(arrayOf("*/*")) } catch (e: Exception) { notice = problem(e) }
                        }) { Text(t("Import", "Импорт"), color = amber) }
                    }
                    if (!ready && notice == null) LinearProgressIndicator()
                    if (ready && records.isEmpty()) Text(t("Save your current settings to reuse them here.",
                        "Сохраните текущие настройки, чтобы выбрать их здесь."), color = Color.LightGray)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 190.dp)) {
                        items(records, key = { it.id }) { recipe ->
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (chosenId == recipe.id) Color(0xFF37312D) else Color.Transparent)
                                .clickable(enabled = !busy) { chosenId = recipe.id }.padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(12.dp).clip(CircleShape).background(tint(recipe.color)))
                                Spacer(Modifier.width(10.dp))
                                Text(recipe.name, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (recipe.id == activeId) Text("✓", color = amber)
                            }
                        }
                    }
                    if (chosen != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(enabled = !busy, onClick = { editor = chosen.id; name = chosen.name; color = chosen.color; notice = null }) {
                                Text(t("Edit", "Изменить"), color = amber)
                            }
                            TextButton(enabled = !busy, onClick = { share(chosen) }) { Text(t("Share", "Экспорт"), color = amber) }
                            TextButton(enabled = !busy, onClick = { deleting = chosen.id; notice = null }) {
                                Text(t("Delete", "Удалить"), color = Color(0xFFF29F95))
                            }
                        }
                    }
                    if (unreadable > 0) Text(t("Some local recipes could not be read. Their files were kept.",
                        "Часть рецептов не читается. Их файлы сохранены."), color = Color.LightGray, fontSize = 12.sp)
                }
                notice?.let { Text(it, color = Color(0xFFF4BB87), fontSize = 13.sp) }
            }
        },
        confirmButton = {
            when {
                editor != null -> TextButton(enabled = !busy && name.isNotBlank(), onClick = {
                    perform {
                        val id = editor; val savedName = name; val savedColor = color
                        val r = withContext(Dispatchers.IO) {
                            if (id == "+") store.create(savedName, savedColor, current) else store.rename(requireNotNull(id), savedName, savedColor)
                        }
                        reload(); chosenId = r.id; editor = null; onChanged(r.id, r.name)
                    }
                }) { Text(t("Save", "Сохранить"), color = amber) }
                deleting != null -> TextButton(enabled = deleteTarget != null && !busy, onClick = {
                    perform {
                        val id = requireNotNull(deleting)
                        withContext(Dispatchers.IO) { store.delete(id) }
                        reload(); chosenId = null; deleting = null; onChanged(id, null)
                    }
                }) { Text(t("Delete", "Удалить"), color = Color(0xFFF29F95)) }
                chosen != null -> TextButton(enabled = !busy, onClick = { onApply(chosen); onClose() }) {
                    Text(t("Apply", "Применить"), color = amber)
                }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) {
            Text(if (editor == null && deleting == null) t("Close", "Закрыть") else t("Cancel", "Отмена"), color = Color.LightGray)
        } }
    )
}
