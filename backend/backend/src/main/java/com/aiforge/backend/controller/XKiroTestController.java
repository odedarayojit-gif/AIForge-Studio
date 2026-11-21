package com.aiforge.backend.controller;

import com.aiforge.backend.service.XKiroService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/test/xkiro")
public class XKiroTestController {

    private final XKiroService xKiroService;

    public XKiroTestController(
            XKiroService xKiroService
    ) {
        this.xKiroService = xKiroService;
    }

    @GetMapping
    public String testXKiro() {

        return xKiroService.generateResponse(
                """
                You are a code verification assistant.
        
                Verify this simple Java code:
        
                public Student getStudentById(Long id) {
                    return repository.findById(id).orElseThrow();
                }
        
                Reply with exactly:
                VERIFICATION_OK
                """
        );
    }
}