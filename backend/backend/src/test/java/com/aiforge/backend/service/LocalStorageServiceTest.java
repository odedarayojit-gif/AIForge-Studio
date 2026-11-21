package com.aiforge.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalStorageServiceTest {

    @TempDir
    Path tempDir;


    @Test
    void shouldRejectDeleteOutsideUploadDirectory()
            throws Exception {

        Path outsideFile =
                tempDir.resolve("important.txt");

        Files.writeString(
                outsideFile,
                "do not delete",
                StandardCharsets.UTF_8
        );


        LocalStorageService service =
                new LocalStorageService();


        assertThrows(
                SecurityException.class,
                () ->
                        service.deleteFile(
                                outsideFile.toString()
                        )
        );


        /*
         * Security check:
         * rejected file must still exist.
         */
        assertTrue(
                Files.exists(outsideFile)
        );
    }

    @Test
    void shouldRejectEmptyUpload()
            throws Exception {

        MockMultipartFile file =
                new MockMultipartFile(
                        "file",
                        "empty.txt",
                        "text/plain",
                        new byte[0]
                );


        LocalStorageService service =
                new LocalStorageService();


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.saveFile(file)
        );
    }

    @Test
    void shouldRejectFileLargerThanMaximumUploadSize()
            throws Exception {

        byte[] oversizedContent =
                new byte[
                        (25 * 1024 * 1024) + 1
                        ];


        MockMultipartFile file =
                new MockMultipartFile(
                        "file",
                        "large-file.bin",
                        "application/octet-stream",
                        oversizedContent
                );


        LocalStorageService service =
                new LocalStorageService();


        assertThrows(
                IllegalArgumentException.class,
                () ->
                        service.saveFile(file)
        );
    }

    @Test
    void shouldStoreTraversalFilenameOnlyInsideUploadsDirectory()
            throws Exception {

        MockMultipartFile file =
                new MockMultipartFile(
                        "file",
                        "../../outside.txt",
                        "text/plain",
                        "safe test content".getBytes(StandardCharsets.UTF_8)
                );


        LocalStorageService service =
                new LocalStorageService();


        String savedFilePath =
                service.saveFile(file);


        Path savedPath =
                Paths.get(savedFilePath)
                        .toAbsolutePath()
                        .normalize();


        Path uploadRoot =
                Paths.get("uploads")
                        .toAbsolutePath()
                        .normalize();


        assertTrue(
                savedPath.startsWith(uploadRoot)
        );

        assertTrue(
                Files.exists(savedPath)
        );


        // Test file cleanup
        service.deleteFile(
                savedPath.toString()
        );
    }
    @Test
    void shouldRejectFilenameWithControlCharacter()
            throws Exception {

        MockMultipartFile file =
                new MockMultipartFile(
                        "file",
                        "bad\nname.txt",
                        "text/plain",
                        "content".getBytes(StandardCharsets.UTF_8)
                );


        LocalStorageService service =
                new LocalStorageService();


        assertThrows(
                SecurityException.class,
                () ->
                        service.saveFile(file)
        );
    }
}