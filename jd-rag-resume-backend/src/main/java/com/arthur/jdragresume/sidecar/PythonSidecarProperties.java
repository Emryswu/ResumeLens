package com.arthur.jdragresume.sidecar;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app.python-sidecar")
public class PythonSidecarProperties {
    private boolean enabled = false;
    private String baseUrl = "http://127.0.0.1:8010";
    private int connectTimeoutMs = 1500;
    private int readTimeoutMs = 5000;
    private int diagnoseTimeoutMs = 15000;
    private boolean pdfLayoutEnabled = true;
    private boolean rerankEnabled = true;
    private int diagnoseMaxPerWindow = 10;
    private int diagnoseIpMaxPerWindow = 30;
    private int diagnoseWindowMinutes = 10;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }

    public int getDiagnoseTimeoutMs() {
        return diagnoseTimeoutMs;
    }

    public void setDiagnoseTimeoutMs(int diagnoseTimeoutMs) {
        this.diagnoseTimeoutMs = diagnoseTimeoutMs;
    }

    public boolean isPdfLayoutEnabled() {
        return pdfLayoutEnabled;
    }

    public void setPdfLayoutEnabled(boolean pdfLayoutEnabled) {
        this.pdfLayoutEnabled = pdfLayoutEnabled;
    }

    public boolean isRerankEnabled() {
        return rerankEnabled;
    }

    public void setRerankEnabled(boolean rerankEnabled) {
        this.rerankEnabled = rerankEnabled;
    }

    public int getDiagnoseMaxPerWindow() {
        return diagnoseMaxPerWindow;
    }

    public void setDiagnoseMaxPerWindow(int diagnoseMaxPerWindow) {
        this.diagnoseMaxPerWindow = diagnoseMaxPerWindow;
    }

    public int getDiagnoseIpMaxPerWindow() {
        return diagnoseIpMaxPerWindow;
    }

    public void setDiagnoseIpMaxPerWindow(int diagnoseIpMaxPerWindow) {
        this.diagnoseIpMaxPerWindow = diagnoseIpMaxPerWindow;
    }

    public int getDiagnoseWindowMinutes() {
        return diagnoseWindowMinutes;
    }

    public void setDiagnoseWindowMinutes(int diagnoseWindowMinutes) {
        this.diagnoseWindowMinutes = diagnoseWindowMinutes;
    }

    public String normalizedBaseUrl() {
        String raw = baseUrl == null ? "" : baseUrl.trim();
        while (raw.endsWith("/")) {
            raw = raw.substring(0, raw.length() - 1);
        }
        return raw;
    }
}
