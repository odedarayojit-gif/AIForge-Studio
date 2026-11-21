package com.aiforge.backend.service;

import com.aiforge.backend.dto.FolderRequest;
import com.aiforge.backend.dto.FolderResponse;
import com.aiforge.backend.entity.Folder;
import com.aiforge.backend.repository.FolderRepository;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class FolderService {

    private final FolderRepository folderRepository;


    public FolderService(FolderRepository folderRepository) {
        this.folderRepository = folderRepository;
    }


    // Create Folder
    public FolderResponse createFolder(FolderRequest request) {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();

        String email = authentication.getName();


        Folder folder = new Folder();

        folder.setName(request.getName());
        folder.setUserEmail(email);
        folder.setCreatedAt(LocalDateTime.now());
        folder.setPinned(false);


        Folder savedFolder =
                folderRepository.save(folder);


        return new FolderResponse(
                savedFolder.getId(),
                savedFolder.getName(),
                savedFolder.getCreatedAt(),
                savedFolder.getPinned()
        );
    }


    // Get All Folders
    public List<FolderResponse> getFolders() {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();

        String email = authentication.getName();


        List<Folder> folders =
                folderRepository
                        .findByUserEmailOrderByCreatedAtDesc(email);


        return folders.stream()
                .map(folder -> new FolderResponse(
                        folder.getId(),
                        folder.getName(),
                        folder.getCreatedAt(),
                        folder.getPinned()
                ))
                .toList();
    }
}