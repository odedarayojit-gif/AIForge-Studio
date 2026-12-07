package com.aiforge.intellij.connector;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.StartupActivity;
import org.jetbrains.annotations.NotNull;

public final class ActiveFileContextStartupActivity implements StartupActivity.DumbAware {

    private static final Logger LOG =
            Logger.getInstance(ActiveFileContextStartupActivity.class);

    @Override
    public void runActivity(@NotNull Project project) {
        if (project.isDisposed()) {
            return;
        }

        Application application = ApplicationManager.getApplication();
        if (application == null) {
            return;
        }

        // Execute on background pooled thread to never block the IntelliJ EDT or project loading
        application.executeOnPooledThread(() -> {
            if (project.isDisposed()) {
                return;
            }

            try {
                ActiveFileContextServer server =
                        project.getService(ActiveFileContextServer.class);

                if (server != null) {
                    server.start();
                }
            } catch (Exception e) {
                LOG.warn("Failed to auto-start AIForge Context Server on project open for: "
                        + project.getName(), e);
            }
        });
    }
}
