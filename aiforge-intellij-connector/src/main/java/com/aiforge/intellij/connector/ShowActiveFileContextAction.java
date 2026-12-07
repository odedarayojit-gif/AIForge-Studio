package com.aiforge.intellij.connector;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;

public class ShowActiveFileContextAction extends AnAction {

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.EDT;
    }

    @Override
    public void update(AnActionEvent event) {
        Project project = event.getProject();
        Presentation presentation = event.getPresentation();

        // Enable and make visible whenever a project is open so users can always
        // inspect context status or trigger idempotent server startup
        presentation.setEnabledAndVisible(project != null);
    }

    @Override
    public void actionPerformed(AnActionEvent event) {

        Project project = event.getProject();

        if (project == null) {
            Messages.showWarningDialog(
                    "No IntelliJ project is currently open.",
                    "AIForge Context Connector"
            );
            return;
        }

        ActiveFileContextServer contextServer =
                project.getService(ActiveFileContextServer.class);

        if (contextServer != null) {
            // Idempotent manual start / takeover for active project
            contextServer.start(true);
        }

        Editor editor = event.getData(CommonDataKeys.EDITOR);

        if (editor == null) {
            editor = FileEditorManager
                    .getInstance(project)
                    .getSelectedTextEditor();
        }

        if (editor == null) {
            if (contextServer != null && contextServer.isRunning()) {
                Messages.showInfoMessage(
                        project,
                        "AIForge Context Server is running at http://127.0.0.1:8765/context\n\nNo active editor file is currently open.",
                        "AIForge Context Connector"
                );
            } else {
                String error = contextServer != null && contextServer.getLastStartupError() != null
                        ? contextServer.getLastStartupError()
                        : "Unknown startup error";
                Messages.showWarningDialog(
                        project,
                        "Could not start AIForge Context Server:\n" + error,
                        "AIForge Context Connector"
                );
            }
            return;
        }

        Document document = editor.getDocument();

        VirtualFile file = FileDocumentManager
                .getInstance()
                .getFile(document);

        if (file == null) {
            file = event.getData(CommonDataKeys.VIRTUAL_FILE);
        }

        if (file == null) {
            Messages.showWarningDialog(
                    project,
                    "Could not identify the active file path.",
                    "AIForge Context Connector"
            );
            return;
        }

        String projectName = project.getName();
        String projectRoot = project.getBasePath();
        String filePath = file.getPath();

        // Reads the current editor buffer, including unsaved changes.
        String fileContent = document.getText();

        int previewLength = Math.min(
                fileContent.length(),
                600
        );

        String preview = fileContent.substring(
                0,
                previewLength
        );

        String serverStatus = (contextServer != null && contextServer.isRunning())
                ? "RUNNING (http://127.0.0.1:8765/context)"
                : "NOT RUNNING" + (contextServer != null && contextServer.getLastStartupError() != null ? " (" + contextServer.getLastStartupError() + ")" : "");

        String result =
                "PROJECT: " + projectName +
                        "\nPROJECT ROOT: " + projectRoot +
                        "\nFILE NAME: " + file.getName() +
                        "\nFILE PATH: " + filePath +
                        "\nSERVER STATUS: " + serverStatus +
                        "\nCONTENT LENGTH: " + fileContent.length() +
                        "\n\nCONTENT PREVIEW:\n" + preview;

        if (fileContent.length() > previewLength) {
            result += "\n\n[Preview truncated. Full content was read.]";
        }

        Messages.showInfoMessage(
                project,
                result,
                "AIForge Active File Context"
        );
    }
}
