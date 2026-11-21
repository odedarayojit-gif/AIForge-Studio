package com.aiforge.backend.controller;

import com.aiforge.backend.dto.AdminLogResponse;
import com.aiforge.backend.dto.AdminStatsResponse;
import com.aiforge.backend.service.AdminService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.aiforge.backend.dto.AdminUserResponse;
import java.util.List;
import com.aiforge.backend.dto.UpdateUserRoleRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private final AdminService adminService;

    public AdminController(AdminService adminService) {
        this.adminService = adminService;
    }

    @PutMapping("/users/{userId}/role")
    public AdminUserResponse updateUserRole(
            @PathVariable Long userId,
            @Valid @RequestBody UpdateUserRoleRequest request
    ) {
        return adminService.updateUserRole(
                userId,
                request
        );
    }

    @GetMapping("/logs/search")
    public Page<AdminLogResponse> searchLogs(
            @RequestParam String keyword,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ){

        return adminService.searchAuditLogs(
                keyword,
                page,
                size
        );
    }

    @GetMapping("/users")
    public List<AdminUserResponse> getUsers() {
        return adminService.getUsers();
    }

    @GetMapping("/test")
    public String adminTest() {
        return "Admin access successful";
    }

    @GetMapping("/stats")
    public AdminStatsResponse getStats() {
        return adminService.getStats();
    }

    @GetMapping("/logs")
    public Page<AdminLogResponse> getLogs(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ){

        return adminService.getAuditLogs(page, size);
    }

    @DeleteMapping("/users/{userId}")
    public String deleteUser(
            @PathVariable Long userId
    ) {

        return adminService.deleteUser(userId);
    }

}