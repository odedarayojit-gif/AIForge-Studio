package com.aiforge.intellij.connector;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorManagerListener;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;

import org.jetbrains.annotations.NotNull;

public final class IdeContextFileEditorListener
        implements FileEditorManagerListener {

    private final Project project;

    public IdeContextFileEditorListener(Project project) {
        this.project = project;
    }

    @Override
    public void fileOpened(
            @NotNull FileEditorManager source,
            @NotNull VirtualFile file
    ) {

        if (project.isDisposed()) {
            return;
        }

        IdeContextPublisher publisher =
                project.getService(IdeContextPublisher.class);

        if (publisher != null) {
            publisher.start();
        }

        ActiveFileContextServer contextServer =
                project.getService(ActiveFileContextServer.class);

        if (contextServer != null && !contextServer.isRunning()) {
            Application application = ApplicationManager.getApplication();
            if (application != null) {
                application.executeOnPooledThread(() -> contextServer.start());
            } else {
                contextServer.start();
            }
        }
    }
}
