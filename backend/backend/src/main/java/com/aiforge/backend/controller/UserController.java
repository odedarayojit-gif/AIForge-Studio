package com.aiforge.backend.controller;

import com.aiforge.backend.dto.UserRegisterRequest;
import com.aiforge.backend.dto.UserResponse;
import com.aiforge.backend.service.UserService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import com.aiforge.backend.dto.UpdateUserRequest;
import com.aiforge.backend.dto.UserRegisterRequest;

@RestController
@RequestMapping("/api/v1/users")
public class UserController {

    private final UserService userService;

    public UserController(UserService userService) {
        this.userService = userService;
    }

    // Get All Users
    @GetMapping
    public List<UserResponse> getAllUsers() {

        return userService.getAllUsers();
    }

    // Get User By Id
    @GetMapping("/{id}")
    public UserResponse getUserById(@PathVariable Long id) {

        return userService.getUserById(id);
    }

    @GetMapping("/profile")
    public UserResponse profile() {

        return userService.getCurrentUserProfile();
    }

    // Update User
    @PutMapping("/{id}")
    public UserResponse updateUser(
            @PathVariable Long id,
            @Valid
            @RequestBody UpdateUserRequest request
    ) {

        return userService.updateUser(
                id,
                request
        );
    }

    // Delete User
    @DeleteMapping("/{id}")
    public String deleteUser(@PathVariable Long id) {

        return userService.deleteUser(id);
    }
}