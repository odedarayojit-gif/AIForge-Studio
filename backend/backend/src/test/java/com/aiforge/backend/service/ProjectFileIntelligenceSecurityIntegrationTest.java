package com.aiforge.backend.service;

import com.aiforge.backend.config.DatabaseMigrationRunner;
import com.aiforge.backend.entity.Project;
import com.aiforge.backend.entity.Role;
import com.aiforge.backend.entity.User;
import com.aiforge.backend.repository.ProjectRepository;
import com.aiforge.backend.repository.UserRepository;
import com.aiforge.backend.security.JwtService;
import com.aiforge.backend.testsupport.DisposablePostgresDatabase;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("test")
class ProjectFileIntelligenceSecurityIntegrationTest {

    private static final DisposablePostgresDatabase ISOLATED_DB =
            DisposablePostgresDatabase.create("project_files_sec", true);

    @DynamicPropertySource
    static void configureIsolatedDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", ISOLATED_DB::getJdbcUrl);
        registry.add("spring.datasource.username", ISOLATED_DB::getUsername);
        registry.add("spring.datasource.password", ISOLATED_DB::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void tearDownIsolatedDatabase() {
        ISOLATED_DB.close();
    }

    @Autowired private WebApplicationContext webApplicationContext;
    @Autowired @Qualifier("springSecurityFilterChain") private Filter springSecurityFilterChain;
    @Autowired private JwtService jwtService;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private DataSource dataSource;

    @TempDir
    Path ownerRoot;

    @TempDir
    Path otherRoot;

    private MockMvc mockMvc;
    private User ownerUser;
    private User otherUser;
    private Project ownerProject;
    private Project otherProject;
    private String ownerWorkerJwt;
    private String otherUserJwt;

    @BeforeEach
    void setUp() throws Exception {
        assertFalse(ISOLATED_DB.getJdbcUrl().contains("aiforge_vector"));
        assertFalse(ISOLATED_DB.getJdbcUrl().contains(":5433"));
        DatabaseMigrationRunner.runMigrations(dataSource);

        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(springSecurityFilterChain)
                .build();

        ownerUser = userRepository.findByEmail("pf_owner@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Project Owner");
            u.setEmail("pf_owner@aiforge.com");
            u.setPassword("hashed-test-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });
        otherUser = userRepository.findByEmail("pf_other@aiforge.com").orElseGet(() -> {
            User u = new User();
            u.setName("Other User");
            u.setEmail("pf_other@aiforge.com");
            u.setPassword("hashed-test-pw");
            u.setRole(Role.USER);
            return userRepository.save(u);
        });

        Files.writeString(ownerRoot.resolve("Sample.java"), "public class Sample { void ping() {} }\n");
        Files.writeString(otherRoot.resolve("Secret.java"), "public class Secret {}\n");

        ownerProject = new Project();
        ownerProject.setName("OwnerProject");
        ownerProject.setProjectPath(ownerRoot.toAbsolutePath().normalize().toString());
        ownerProject.setUserEmail(ownerUser.getEmail());
        ownerProject = projectRepository.save(ownerProject);

        otherProject = new Project();
        otherProject.setName("OtherProject");
        otherProject.setProjectPath(otherRoot.toAbsolutePath().normalize().toString());
        otherProject.setUserEmail(otherUser.getEmail());
        otherProject = projectRepository.save(otherProject);

        ownerWorkerJwt = jwtService.generateWorkerToken(ownerUser.getEmail());
        otherUserJwt = jwtService.generateToken(otherUser.getEmail());
    }

    @Test
    void workerScopeAllowedOnReadOnlyEndpointsAndDeniedOnOpenCheckAndCrossUserProject() throws Exception {
        // Unauthenticated denied
        mockMvc.perform(post("/api/v1/project-files/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Sample\",\"searchMode\":\"filename\"}"))
                .andExpect(status().is4xxClientError());

        // Worker allowed on search, list-directory, read, cancel for own project
        mockMvc.perform(post("/api/v1/project-files/search")
                        .header("Authorization", "Bearer " + ownerWorkerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Sample\",\"searchMode\":\"symbol\",\"projectId\":" + ownerProject.getId() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mockMvc.perform(post("/api/v1/project-files/list-directory")
                        .header("Authorization", "Bearer " + ownerWorkerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"relativeDirectory\":\".\",\"projectId\":" + ownerProject.getId() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mockMvc.perform(post("/api/v1/project-files/read")
                        .header("Authorization", "Bearer " + ownerWorkerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"relativePath\":\"Sample.java\",\"projectId\":" + ownerProject.getId() + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        mockMvc.perform(post("/api/v1/project-files/cancel/srch-worker-1")
                        .header("Authorization", "Bearer " + ownerWorkerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        // Worker DENIED on open-check
        mockMvc.perform(post("/api/v1/project-files/open-check")
                        .header("Authorization", "Bearer " + ownerWorkerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"relativePath\":\"Sample.java\",\"projectId\":" + ownerProject.getId() + "}"))
                .andExpect(status().isForbidden());

        // Worker DENIED on another user's project
        mockMvc.perform(post("/api/v1/project-files/search")
                        .header("Authorization", "Bearer " + ownerWorkerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Secret\",\"searchMode\":\"filename\",\"projectId\":" + otherProject.getId() + "}"))
                .andExpect(status().isForbidden());

        // Other user DENIED on owner's project
        mockMvc.perform(post("/api/v1/project-files/read")
                        .header("Authorization", "Bearer " + otherUserJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"relativePath\":\"Sample.java\",\"projectId\":" + ownerProject.getId() + "}"))
                .andExpect(status().isForbidden());
    }
}
