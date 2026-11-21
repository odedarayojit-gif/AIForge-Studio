package com.aiforge.backend.service;

import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

public interface StorageService {


    String saveFile(
            MultipartFile file
    ) throws IOException;



    void deleteFile(
            String filePath
    ) throws IOException;

}