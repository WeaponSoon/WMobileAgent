package com.wmobile.agent.ui

import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.nio.file.Files

object FileDialogs {
    fun chooseFiles(title: String = "选择文件", allowMultiple: Boolean = true, initialDir: File? = null): List<File> {
        val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
        dialog.isMultipleMode = allowMultiple
        if (initialDir != null && initialDir.isDirectory) dialog.directory = initialDir.absolutePath
        dialog.isVisible = true
        val files = dialog.files
        return files?.filter { it.exists() }?.toList().orEmpty()
    }

    fun chooseDirectory(title: String = "选择文件夹", initialDir: File? = null): File? {
        val previous = System.getProperty("apple.awt.fileDialogForDirectories")
        return try {
            System.setProperty("apple.awt.fileDialogForDirectories", "true")
            val dialog = FileDialog(null as Frame?, title, FileDialog.LOAD)
            if (initialDir != null && initialDir.isDirectory) dialog.directory = initialDir.absolutePath
            dialog.isVisible = true
            val dir = dialog.directory
            val file = dialog.file
            if (dir.isNullOrBlank() || file.isNullOrBlank()) {
                null
            } else {
                File(dir, file).let { if (it.isDirectory) it else it.parentFile }
            }
        } finally {
            if (previous == null) System.clearProperty("apple.awt.fileDialogForDirectories")
            else System.setProperty("apple.awt.fileDialogForDirectories", previous)
        }
    }

    fun chooseSaveFile(title: String = "保存文件", defaultName: String = "", initialDir: File? = null): File? {
        val dialog = FileDialog(null as Frame?, title, FileDialog.SAVE)
        if (!defaultName.isNullOrBlank()) dialog.file = defaultName
        if (initialDir != null && initialDir.isDirectory) dialog.directory = initialDir.absolutePath
        dialog.isVisible = true
        val dir = dialog.directory ?: return null
        val file = dialog.file ?: return null
        return File(dir, file)
    }

    fun revealInFinder(file: File) {
        runCatching {
            val target = if (file.exists()) file else file.parentFile ?: file
            val command = if (target.isDirectory) {
                listOf("/usr/bin/open", target.absolutePath)
            } else {
                listOf("/usr/bin/open", "-R", target.absolutePath)
            }
            ProcessBuilder(command).start()
        }
    }

    fun openWithDefaultApp(file: File) {
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(file)
            } else {
                ProcessBuilder("/usr/bin/open", file.absolutePath).start()
            }
        }
    }

    fun openUrlInSystemBrowser(url: String) {
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(java.net.URI(url))
            } else {
                ProcessBuilder("/usr/bin/open", url).start()
            }
        }
    }

    fun isImageFile(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico")
    }

    fun isTextFile(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in setOf(
            "txt", "md", "markdown", "json", "jsonc", "jsonl", "xml", "yaml", "yml", "csv", "tsv",
            "log", "ini", "conf", "config", "toml", "properties", "gradle", "kts", "kt", "java",
            "py", "js", "mjs", "jsx", "ts", "tsx", "html", "htm", "css", "scss", "less", "sh", "zsh",
            "bat", "ps1", "sql", "c", "h", "cpp", "hpp", "cc", "go", "rs", "rb", "php", "swift",
            "dart", "vue", "svelte", "rst", "tex", "lua", "pl", "r", "cs", "vb", "proto", "graphql",
            "env", "gitignore", "gitattributes", "editorconfig", "dockerfile", "makefile",
        ) || file.name.lowercase() in setOf("dockerfile", "makefile", "license", "readme")
    }

    fun readImageBytes(file: File): ByteArray? = runCatching {
        if (file.length() > 50L * 1024 * 1024) return null
        Files.readAllBytes(file.toPath())
    }.getOrNull()
}
