package com.cyport.android

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * Import of Cyberpunk 2077 save games into the app's private game data.
 *
 * The game (the macOS build) keeps its saves in "~/Library/Application Support/CD Projekt Red/Cyberpunk 2077/saves";
 * the runtime maps "~" to `<files>/cp2077_data/home` (runtime/darwin/darwin_errno_fs.cpp, remap_darwin_path), so the
 * saves live in [savesDir]. One save is one folder (ManualSave-N, AutoSave-N, QuickSave-N, PointOfNoReturn ...)
 * with `sav.dat`, a `metadata*.json` and `screenshot.png`. On Windows the same folders are in
 * "%USERPROFILE%\Saved Games\CD Projekt Red\Cyberpunk 2077".
 *
 * A "save folder" is recognised by its `sav.dat`, wherever it sits in the .zip or the chosen folder, so the player may
 * pick the whole "Cyberpunk 2077" folder, the "saves" folder, one save folder, or a .zip of any of them.
 * Imported saves never overwrite existing ones: on a name clash the new folder gets a numeric suffix.
 */
object SaveStore {
    private const val SAVE_MAIN = "sav.dat"
    private const val MAX_TREE_DEPTH = 8

    class Result(val imported: List<String>)

    fun savesDir(ctx: Context): File =
        File(ctx.filesDir, "cp2077_data/home/Library/Application Support/CD Projekt Red/Cyberpunk 2077/saves")

    /** Names of the save folders already there (those that contain sav.dat), oldest name first. */
    fun list(ctx: Context): List<String> =
        savesDir(ctx).listFiles { f -> f.isDirectory && File(f, SAVE_MAIN).isFile }
            ?.map { it.name }?.sorted().orEmpty()

    // ------------------------------------------------------------------------------------------------ .zip

    fun importZip(ctx: Context, uri: Uri, zipName: String): Result {
        // Pass 1: which folders hold a sav.dat.
        val slots = LinkedHashSet<String>()
        openZip(ctx, uri).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                if (e.isDirectory) continue
                val path = normalize(e.name)
                if (leaf(path).equals(SAVE_MAIN, ignoreCase = true)) slots += parent(path)
            }
        }
        if (slots.isEmpty()) throw IOException(noSaveMessage())

        // Pass 2: copy the files that sit directly in those folders into a staging folder.
        val staging = newStaging(ctx)
        try {
            val staged = LinkedHashMap<String, File>()  // zip folder -> staging folder
            openZip(ctx, uri).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    if (e.isDirectory) continue
                    val path = normalize(e.name)
                    val dir = parent(path)
                    if (dir !in slots) continue
                    val name = leaf(path)
                    if (name.isEmpty() || name == "." || name == "..") continue
                    val slotDir = staged.getOrPut(dir) { File(staging, "s${staged.size}").apply { mkdirs() } }
                    File(slotDir, name).outputStream().use { zin.copyTo(it) }
                }
            }
            val named = staged.map { (dir, folder) ->
                // A .zip with sav.dat at its root: name the save after the .zip.
                val base = if (dir.isEmpty()) zipName.substringBeforeLast('.') else leaf(dir)
                base to folder
            }
            return Result(commit(ctx, named))
        } finally {
            staging.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------------------------------------ folder (SAF tree)

    private class Doc(val id: String, val name: String, val isDir: Boolean)

    fun importTree(ctx: Context, tree: Uri): Result {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = docName(ctx, tree, rootId)
        val slots = ArrayList<Pair<String, String>>()  // (document id, folder name)
        findSlots(ctx, tree, rootId, rootName, 0, slots)
        if (slots.isEmpty()) throw IOException(noSaveMessage())

        val staging = newStaging(ctx)
        try {
            val named = slots.mapIndexed { i, (id, name) ->
                val folder = File(staging, "s$i").apply { mkdirs() }
                for (child in children(ctx, tree, id)) {
                    if (child.isDir || child.name.isEmpty() || child.name == "." || child.name == "..") continue
                    val src = DocumentsContract.buildDocumentUriUsingTree(tree, child.id)
                    val input = ctx.contentResolver.openInputStream(src)
                        ?: throw IOException(tr("could not open ${child.name}", "не удалось открыть ${child.name}"))
                    input.use { ins -> File(folder, child.name.replace('/', '_')).outputStream().use { ins.copyTo(it) } }
                }
                name to folder
            }
            return Result(commit(ctx, named))
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun findSlots(ctx: Context, tree: Uri, id: String, name: String, depth: Int, out: MutableList<Pair<String, String>>) {
        val kids = children(ctx, tree, id)
        if (kids.any { !it.isDir && it.name.equals(SAVE_MAIN, ignoreCase = true) }) {
            out += id to name
            return  // a save folder holds no further saves
        }
        if (depth >= MAX_TREE_DEPTH) return
        for (k in kids) if (k.isDir) findSlots(ctx, tree, k.id, k.name, depth + 1, out)
    }

    private fun children(ctx: Context, tree: Uri, parentId: String): List<Doc> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val out = ArrayList<Doc>()
        ctx.contentResolver.query(
            uri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                out += Doc(c.getString(0), c.getString(1) ?: "", c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }
        return out
    }

    private fun docName(ctx: Context, tree: Uri, id: String): String {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return "imported"
    }

    // ------------------------------------------------------------------------------------------------ shared

    private fun noSaveMessage() = tr(
        "no save found: a save is a folder with sav.dat in it (Windows: Saved Games\\CD Projekt Red\\Cyberpunk 2077)",
        "сохранений не найдено: сохранение — это папка с файлом sav.dat (Windows: Saved Games\\CD Projekt Red\\Cyberpunk 2077)",
    )

    private fun newStaging(ctx: Context): File {
        val dir = File(savesDir(ctx).parentFile, "saves_import_tmp")
        dir.deleteRecursively()
        if (!dir.mkdirs()) throw IOException(tr("could not create the work folder", "не удалось создать рабочую папку"))
        return dir
    }

    /** Moves the staged folders into the saves folder under free names; returns the names they got. */
    private fun commit(ctx: Context, staged: List<Pair<String, File>>): List<String> {
        val saves = savesDir(ctx)
        if (!saves.isDirectory && !saves.mkdirs()) {
            throw IOException(tr("could not create the saves folder", "не удалось создать папку сохранений"))
        }
        val names = ArrayList<String>()
        for ((rawName, folder) in staged) {
            val base = sanitize(rawName)
            var name = base
            var n = 2
            while (File(saves, name).exists()) name = "$base-$n".also { n++ }
            if (!folder.renameTo(File(saves, name))) {
                throw IOException(tr("could not move the save $name into place", "не удалось поместить сохранение $name на место"))
            }
            names += name
        }
        return names
    }

    private fun sanitize(name: String): String {
        val s = name.trim().replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").trim('.', ' ')
        return s.ifEmpty { "imported" }
    }

    private fun openZip(ctx: Context, uri: Uri): ZipInputStream =
        ZipInputStream(
            ctx.contentResolver.openInputStream(uri)
                ?: throw IOException(tr("could not open the file", "не удалось открыть файл")),
        )

    /** Zip entry name with '/' separators and no leading or trailing slash (Windows tools write '\'). */
    private fun normalize(name: String): String = name.replace('\\', '/').trim('/')

    private fun leaf(path: String): String = path.substringAfterLast('/')

    private fun parent(path: String): String = if ('/' in path) path.substringBeforeLast('/') else ""
}
