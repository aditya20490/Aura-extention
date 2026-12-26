package com.universalfiles.app.ui

import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.universalfiles.app.AppViewModel
import com.universalfiles.app.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

private const val MAX_SIDE = 4096
private val FORMATS = listOf("JPG", "PNG", "WEBP", "WEBP lossless", "GIF", "BMP", "TIFF", "ICO", "PDF")

private fun nameOf(ctx: Context, uri: Uri): String {
    if (uri.scheme == "file") return File(uri.path ?: "photo").name
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) return it.getString(0) ?: "photo"
    }
    return "photo"
}

private fun decode(ctx: Context, uri: Uri): Bitmap {
    val cr = ctx.contentResolver
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val big = maxOf(w, h)
            if (big > MAX_SIDE) d.setTargetSize(maxOf(1, w * MAX_SIDE / big), maxOf(1, h * MAX_SIDE / big))
        }
    }
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
    var sample = 1
    while (maxOf(o.outWidth, o.outHeight) / sample > MAX_SIDE) sample *= 2
    val b = cr.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: error("Unsupported image")
    val deg = try {
        when (cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }) {
            6 -> 90f
            3 -> 180f
            8 -> 270f
            else -> 0f
        }
    } catch (e: Exception) {
        0f
    }
    if (deg == 0f) return b
    return Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg) }, true)
}

@Suppress("DEPRECATION")
private fun encode(src: Bitmap, format: String, quality: Int, out: OutputStream) {
    var b = src
    // These outputs have no transparency here, so put them on white.
    if (format in listOf("JPG", "BMP", "GIF") && b.hasAlpha()) {
        b = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawColor(Color.WHITE)
            drawBitmap(src, 0f, 0f, null)
        }
    }
    fun compress(f: Bitmap.CompressFormat, q: Int, to: OutputStream = out, image: Bitmap = b) {
        check(image.compress(f, q, to)) { "Encoding failed" }
    }
    fun pixels() = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    when (format) {
        "JPG" -> compress(Bitmap.CompressFormat.JPEG, quality)
        "PNG" -> compress(Bitmap.CompressFormat.PNG, 100)
        "WEBP" -> compress(if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP, quality)
        "WEBP lossless" -> if (Build.VERSION.SDK_INT >= 30) compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100)
        "GIF" -> Encoders.gif(pixels(), b.width, b.height, out)
        "BMP" -> Encoders.bmp(pixels(), b.width, b.height, out)
        "TIFF" -> Encoders.tiff(pixels(), b.width, b.height, out)
        "ICO" -> {
            val k = minOf(1f, 256f / maxOf(b.width, b.height))
            val s = Bitmap.createScaledBitmap(b, maxOf(1, (b.width * k).toInt()), maxOf(1, (b.height * k).toInt()), true)
            val png = ByteArrayOutputStream()
            compress(Bitmap.CompressFormat.PNG, 100, png, s)
            fun le(v: Int, n: Int) = repeat(n) { out.write(v ushr (8 * it)) }
            le(0, 2); le(1, 2); le(1, 2)
            le(s.width, 1); le(s.height, 1); le(0, 2); le(1, 2); le(32, 2)
            le(png.size(), 4); le(22, 4)
            png.writeTo(out)
        }
        "PDF" -> {
            val doc = PdfDocument()
            val page = doc.startPage(PdfDocument.PageInfo.Builder(b.width, b.height, 1).create())
            page.canvas.drawBitmap(b, 0f, 0f, null)
            doc.finishPage(page)
            doc.writeTo(out)
            doc.close()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConvertScreen(vm: AppViewModel, path: String?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf(listOfNotNull(path?.let { Uri.fromFile(File(it)) })) }
    var format by remember { mutableStateOf("JPG") }
    var quality by remember { mutableFloatStateOf(92f) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) {
            picked = it
            status = ""
        }
    }

    fun convert() {
        busy = true
        scope.launch {
            var ok = 0
            val failed = ArrayList<String>()
            picked.forEachIndexed { i, uri ->
                status = "Converting ${i + 1} of ${picked.size}…"
                withContext(Dispatchers.IO) {
                    var name = "photo"
                    try {
                        name = nameOf(ctx, uri)
                        val bitmap = decode(ctx, uri)
                        val out = name.substringBeforeLast('.') + "." + format.substringBefore(' ').lowercase()
                        Downloads.save(ctx, out, null) { encode(bitmap, format, quality.toInt(), it) }
                        ok++
                    } catch (e: Throwable) {
                        failed.add(name)
                    }
                }
            }
            status = "Saved $ok file(s) to Download." +
                if (failed.isEmpty()) "" else "\nCouldn't convert: " + failed.joinToString()
            busy = false
        }
    }

    ViewerScaffold(title = "Photo converter", snackbar = vm.snackbar, onBack = { vm.closeOverlay() }) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Button(onClick = { picker.launch(arrayOf("image/*")) }, enabled = !busy) { Text("Choose photos") }
            Text(if (picked.isEmpty()) "No photos selected" else "${picked.size} photo(s) selected")
            Text("Convert to", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FORMATS.filter { it != "WEBP lossless" || Build.VERSION.SDK_INT >= 30 }.forEach {
                    FilterChip(selected = format == it, onClick = { format = it }, label = { Text(it) })
                }
            }
            if (format == "JPG" || format == "WEBP") {
                Text("Quality: ${quality.toInt()}")
                Slider(value = quality, onValueChange = { quality = it }, valueRange = 10f..100f)
            }
            Button(onClick = { convert() }, enabled = !busy && picked.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
                Text("Convert and download")
            }
            Text(status)
        }
    }
}
