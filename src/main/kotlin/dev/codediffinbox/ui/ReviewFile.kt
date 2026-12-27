package dev.codediffinbox.ui

import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import dev.codediffinbox.msg
import java.nio.file.Path

/** 只供内存中的审查标签使用，不注册文件扩展名，也不参与其他文件的图标查询。 */
private object ReviewFileType : FileType {
    private val icon = IconLoader.getIcon("/icons/codeDiffInbox.svg", ReviewFileType::class.java)
    override fun getName() = "dev.codediffinbox.File"
    override fun getDescription() = msg("review.type")
    override fun getDefaultExtension() = ""
    override fun getIcon() = icon
    override fun isBinary() = true
    override fun isReadOnly() = true
}

/** 只作为标签标识，无工作区文件、源文本或快照引用。 */
class ReviewFile(val session: Session, val origin: Path) :
    LightVirtualFile(
        msg("review.title", visible(session.repo.name).replace('/', '∕'), session.mode.title),
        ReviewFileType, ""
    ) {
    // Only populated by an explicit picker selection, never by a background watcher.
    var listedHead: String? = null
        internal set

    init {
        isWritable = false
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
        putUserData(FileEditorManagerKeys.FORBID_PREVIEW_TAB, true)
    }

    override fun getPath() = "/code-diff-inbox/${session.id}/$name"
}

class ReviewProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is ReviewFile
    override fun createEditor(project: Project, file: VirtualFile) = ReviewEditor(project, file as ReviewFile)
    override fun getEditorTypeId() = "dev.codediffinbox.editor"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}
