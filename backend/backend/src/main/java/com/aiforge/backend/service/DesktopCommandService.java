package com.aiforge.backend.service;

import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class DesktopCommandService {

    private static final Map<String, String> APPLICATIONS =
            new LinkedHashMap<>();

    static {
        APPLICATIONS.put("whatsapp", "WhatsApp");
        APPLICATIONS.put("whats app", "WhatsApp");

        APPLICATIONS.put("chrome", "Google Chrome");
        APPLICATIONS.put("google chrome", "Google Chrome");

        APPLICATIONS.put("vs code", "Visual Studio Code");
        APPLICATIONS.put("visual studio code", "Visual Studio Code");
        APPLICATIONS.put("vscode", "Visual Studio Code");

        APPLICATIONS.put("notepad", "Notepad");

        APPLICATIONS.put("calculator", "Calculator");
        APPLICATIONS.put("calc", "Calculator");
    }

    public LaunchResult launchApplication(
            String command
    ) {

        if (command == null ||
                command.isBlank()) {

            return new LaunchResult(
                    false,
                    null,
                    "Desktop application command is empty."
            );
        }

        String normalized =
                command
                        .toLowerCase(Locale.ROOT)
                        .trim();

        String applicationName = null;

        for (Map.Entry<String, String> entry :
                APPLICATIONS.entrySet()) {

            if (
                    normalized.equals(entry.getKey()) ||
                            normalized.contains(entry.getKey())
            ) {

                applicationName =
                        entry.getValue();

                break;
            }
        }

        if (applicationName == null) {

            return new LaunchResult(
                    false,
                    null,
                    "This desktop application is not supported yet."
            );
        }

        return launchInstalledWindowsApp(
                applicationName
        );
    }

    private LaunchResult launchInstalledWindowsApp(
            String applicationName
    ) {

        try {

            String escapedName =
                    applicationName
                            .replace(
                                    "'",
                                    "''"
                            );

            String powershellScript =
                    """
                    $app = Get-StartApps |
                        Where-Object {
                            $_.Name -like '*%s*'
                        } |
                        Select-Object -First 1

                    if ($null -eq $app) {
                        exit 2
                    }

                    Write-Output $app.AppID
                    """.formatted(
                            escapedName
                    );

            Process lookupProcess =
                    new ProcessBuilder(
                            "powershell.exe",
                            "-NoProfile",
                            "-NonInteractive",
                            "-Command",
                            powershellScript
                    )
                            .redirectErrorStream(true)
                            .start();

            boolean finished =
                    lookupProcess.waitFor(
                            8,
                            TimeUnit.SECONDS
                    );

            if (!finished) {

                lookupProcess.destroyForcibly();

                return new LaunchResult(
                        false,
                        applicationName,
                        "Windows application lookup timed out."
                );
            }

            String appId = "";

            try (
                    BufferedReader reader =
                            new BufferedReader(
                                    new InputStreamReader(
                                            lookupProcess
                                                    .getInputStream(),
                                            StandardCharsets.UTF_8
                                    )
                            )
            ) {

                String line;

                while (
                        (line = reader.readLine())
                                != null
                ) {

                    String trimmed =
                            line.trim();

                    if (!trimmed.isBlank()) {
                        appId = trimmed;
                    }
                }
            }

            if (
                    lookupProcess.exitValue() != 0 ||
                            appId.isBlank()
            ) {

                return new LaunchResult(
                        false,
                        applicationName,
                        applicationName +
                                " was not found in the Windows Start menu."
                );
            }

            Process launchProcess =
                    new ProcessBuilder(
                            "explorer.exe",
                            "shell:AppsFolder\\" + appId
                    )
                            .start();

            boolean launchFinished =
                    launchProcess.waitFor(
                            5,
                            TimeUnit.SECONDS
                    );

            if (!launchFinished) {
                launchProcess.destroy();
            }

            System.out.println(
                    "===================================="
            );

            System.out.println(
                    "DESKTOP APPLICATION LAUNCHED"
            );

            System.out.println(
                    "APP = " + applicationName
            );

            System.out.println(
                    "APP ID = " + appId
            );

            System.out.println(
                    "===================================="
            );

            return new LaunchResult(
                    true,
                    applicationName,
                    applicationName +
                            " launched successfully."
            );

        } catch (Exception e) {

            System.out.println(
                    "DESKTOP APP LAUNCH ERROR = "
                            + e.getMessage()
            );

            return new LaunchResult(
                    false,
                    applicationName,
                    "Failed to launch " +
                            applicationName +
                            ": " +
                            e.getMessage()
            );
        }
    }

    public record LaunchResult(
            boolean success,
            String application,
            String message
    ) {
    }
}