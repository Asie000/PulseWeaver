package com.pulseweaver.web;

import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.service.DashboardService;
import com.pulseweaver.service.SourceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    private final DashboardService dashboardService;
    private final SourceService sourceService;

    public DashboardController(DashboardService dashboardService, SourceService sourceService) {
        this.dashboardService = dashboardService;
        this.sourceService = sourceService;
    }

    @GetMapping("/overview")
    public ApiResponse<Map<String, Object>> overview() {
        return ApiResponse.ok(dashboardService.overview());
    }

    @GetMapping("/trends")
    public ApiResponse<List<Map<String, Object>>> trends(@RequestParam(defaultValue = "7") int days) {
        return ApiResponse.ok(dashboardService.trends(days));
    }

    @PostMapping("/collect-now")
    public ApiResponse<Map<String, Object>> collectNow() {
        return ApiResponse.ok(sourceService.fetchAll());
    }
}
