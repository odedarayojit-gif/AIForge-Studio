package com.aiforge.backend.dto;

public class HealthResponse {

    private String status;
    private String application;
    private String version;
    private String developer;
    private String framework;

    public HealthResponse() {
    }

    public HealthResponse(String status,
                          String application,
                          String version,
                          String developer,
                          String framework) {

        this.status = status;
        this.application = application;
        this.version = version;
        this.developer = developer;
        this.framework = framework;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getApplication() {
        return application;
    }

    public void setApplication(String application) {
        this.application = application;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public String getDeveloper() {
        return developer;
    }

    public void setDeveloper(String developer) {
        this.developer = developer;
    }

    public String getFramework() {
        return framework;
    }

    public void setFramework(String framework) {
        this.framework = framework;
    }
}