package com.aiforge.backend.service;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;

@Service
public class LocalStorageService implements StorageService {


    private static final long MAX_UPLOAD_SIZE_BYTES =
            25L * 1024 * 1024;

    private final Path uploadPath =
            Paths.get("uploads");


    public LocalStorageService() {

        try {

            if (!Files.exists(uploadPath)) {

                Files.createDirectories(uploadPath);

            }

        } catch (IOException e) {

            throw new RuntimeException(
                    "Could not create upload directory"
            );
        }
    }


    @Override
    public String saveFile(
            MultipartFile file
    ) throws IOException {

        if (file == null) {

            throw new IllegalArgumentException(
                    "File is required."
            );
        }

        if (file.isEmpty()) {

            throw new IllegalArgumentException(
                    "Uploaded file cannot be empty."
            );
        }


        if (file.getSize() > MAX_UPLOAD_SIZE_BYTES) {

            throw new IllegalArgumentException(
                    "Uploaded file exceeds the maximum allowed size of 25 MB."
            );
        }

        String originalFileName =
                file.getOriginalFilename();


        if (
                originalFileName == null
                        || originalFileName.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "File name is required."
            );
        }


        /*
         * Browser/client supplied path hatao.
         *
         * Example:
         * ../../secret.txt
         * C:\temp\secret.txt
         *
         * -> secret.txt
         */
        String normalizedName =
                originalFileName
                        .replace("\\", "/");


        String safeOriginalFileName =
                normalizedName.substring(
                        normalizedName.lastIndexOf("/") + 1
                );


        if (
                safeOriginalFileName.isBlank()
                        || safeOriginalFileName.equals(".")
                        || safeOriginalFileName.equals("..")
        ) {

            throw new SecurityException(
                    "Invalid file name."
            );
        }


        if (
                safeOriginalFileName
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid file name."
            );
        }
        Path realUploadRoot =
                uploadPath
                        .toAbsolutePath()
                        .normalize()
                        .toRealPath();


        String fileName =
                UUID.randomUUID()
                        + "_"
                        + safeOriginalFileName;

        Path path =
                realUploadRoot
                        .resolve(fileName)
                        .normalize();


        /*
         * Defense-in-depth:
         * final destination uploads directory
         * ke andar hi honi chahiye.
         */
        if (!path.startsWith(realUploadRoot)) {

            throw new SecurityException(
                    "Upload outside storage directory is blocked."
            );
        }

        try (
                var inputStream =
                        file.getInputStream();

                var outputStream =
                        Files.newOutputStream(
                                path,
                                StandardOpenOption.CREATE_NEW,
                                StandardOpenOption.WRITE
                        )
        ) {

            inputStream.transferTo(
                    outputStream
            );
        }


        return path.toString();
    }
    @Override
    public void deleteFile(
            String filePath
    ) throws IOException {

        if (
                filePath == null
                        || filePath.isBlank()
        ) {

            throw new IllegalArgumentException(
                    "File path is required."
            );
        }


        /*
         * InvalidPathException se pehle
         * malicious control characters block karo.
         */
        if (
                filePath
                        .chars()
                        .anyMatch(
                                Character::isISOControl
                        )
        ) {

            throw new SecurityException(
                    "Invalid file path."
            );
        }


        Path realUploadRoot =
                uploadPath
                        .toAbsolutePath()
                        .normalize()
                        .toRealPath();


        Path requestedFile =
                Paths.get(filePath)
                        .toAbsolutePath()
                        .normalize();


        /*
         * Lexical traversal protection.
         *
         * uploads directory ke bahar kisi file
         * ko delete nahi kar sakte.
         */
        if (!requestedFile.startsWith(realUploadRoot)) {

            throw new SecurityException(
                    "File deletion outside upload directory is blocked."
            );
        }


        /*
         * File already missing hai to safely return.
         */
        if (!Files.exists(requestedFile)) {

            return;
        }


        Path realFile =
                requestedFile.toRealPath();


        /*
         * Symlink escape protection.
         */
        if (!realFile.startsWith(realUploadRoot)) {

            throw new SecurityException(
                    "Symlink deletion outside upload directory is blocked."
            );
        }

        if (Files.isSymbolicLink(uploadPath)) {

            throw new SecurityException(
                    "Upload directory cannot be a symbolic link."
            );
        }


        if (!Files.isRegularFile(realFile)) {

            throw new SecurityException(
                    "Only regular uploaded files can be deleted."
            );
        }


        Files.deleteIfExists(
                realFile
        );
    }

}