package com.pulseweaver.web;

import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.common.Json;
import com.pulseweaver.service.SourceService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/sources")
public class SourceController {
    private final SourceService sourceService;

    public SourceController(SourceService sourceService) {
        this.sourceService = sourceService;
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list() { return ApiResponse.ok(sourceService.list()); }

    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) { return ApiResponse.ok(sourceService.create(body)); }

    @PutMapping("/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(sourceService.update(id, body));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable long id) {
        sourceService.delete(id);
        return ApiResponse.ok(Map.of("deleted", id));
    }

    @PostMapping("/{id}/test-fetch")
    public ApiResponse<Map<String, Object>> testFetch(@PathVariable long id) {
        return ApiResponse.ok(sourceService.testFetch(id));
    }

    @PostMapping("/{id}/reset-circuit")
    public ApiResponse<Map<String, Object>> resetCircuit(@PathVariable long id) {
        return ApiResponse.ok(sourceService.resetCircuit(id));
    }

    @PostMapping("/{id}/fetch-now")
    public ApiResponse<Map<String, Object>> fetchNow(@PathVariable long id) {
        return ApiResponse.ok(sourceService.fetchNow(id));
    }

    @PostMapping("/fetch-all")
    public ApiResponse<Map<String, Object>> fetchAll() {
        return ApiResponse.ok(sourceService.fetchAll());
    }

    @GetMapping(value = "/opml/export", produces = MediaType.APPLICATION_XML_VALUE)
    public ResponseEntity<String> exportOpml() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"pulseweaver-subscriptions.opml\"")
                .contentType(new MediaType("text", "x-opml", StandardCharsets.UTF_8))
                .body(sourceService.exportOpml());
    }

    @PostMapping("/opml/import")
    public ApiResponse<Map<String, Object>> importOpml(@RequestBody Object body) {
        String xml = body instanceof Map<?, ?> ? Json.str(Json.safeMap(body).get("xml"), "") : String.valueOf(body);
        return ApiResponse.ok(sourceService.importOpml(xml));
    }
}
