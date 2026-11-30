package io.github.danything.denpatv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.danything.denpatv.data.CharacterType
import io.github.danything.denpatv.data.TextRequest

/**
 * **データ放送の文字入力** (文書の入力欄。ページの `textInput`)。denpa のブラウザの「文字の入力」と同じ中身を、テレビの窓で出す。
 *
 * - 欄はふつうの入力欄なので、テレビの日本語入力 (画面のキーボード・音声入力) がそのまま使える。開いたら欄にフォーカスしてキーボードを出す
 * - 字の数 (`maxLength`) だけここで切る。打てる字の種類は縛らず、決めたあとページが合わせる。`number` の欄は数字のキーボード、`password` の欄は字を伏せる
 * - 「決定」で打った字を、「閉じる」と戻るで取消 (null) を `onDone` に返す。開いている間のキーはこの窓が受ける (文書へは渡さない)
 */
@Composable
fun DataTextInput(request: TextRequest, onDone: (String?) -> Unit) {
    // 文書が別の欄を開き直したら、打っていた字を捨てて新しい欄の値から。字の数は変換を決めたあとで切る (変換中に切ると変換が途切れる)
    var field by remember(request) { mutableStateOf(TextFieldValue(request.value.take(request.maxLength))) }
    val text = field.text.take(request.maxLength)
    val focus = remember { FocusRequester() }
    Dialog(onDismissRequest = { onDone(null) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // キーボードは窓 (Dialog) のもの
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(request) {
            runCatching { focus.requestFocus() }
            keyboard?.show()
        }
        Box(Modifier.ignoreHeldCenter().fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier
                    .background(MaterialTheme.colorScheme.surface, CardShape)
                    .padding(horizontal = 40.dp, vertical = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("文字の入力", style = MaterialTheme.typography.headlineSmall)
                Text("データ放送に入れる文字", style = MaterialTheme.typography.titleSmall)
                BasicTextField(
                    value = field,
                    onValueChange = { field = if (it.composition == null && it.text.length > request.maxLength) TextFieldValue(it.text.take(request.maxLength), TextRange(request.maxLength)) else it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                    visualTransformation = if (request.password) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = when {
                            request.characterType == CharacterType.NUMBER && request.password -> KeyboardType.NumberPassword
                            request.characterType == CharacterType.NUMBER -> KeyboardType.Number
                            request.password -> KeyboardType.Password
                            else -> KeyboardType.Text
                        },
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onDone(text) }),
                    modifier = Modifier
                        .focusRequester(focus)
                        .width(560.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                        .padding(14.dp),
                )
                Text(request.hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DenpaButton(onClick = { onDone(text) }) { Text("決定") }
                    DenpaButton(onClick = { onDone(null) }, primary = false) { Text("閉じる") }
                }
            }
        }
    }
}
