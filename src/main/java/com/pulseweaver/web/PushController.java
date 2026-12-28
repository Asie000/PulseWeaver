package com.pulseweaver.web;

import com.pulseweaver.common.ApiResponse;
import com.pulseweaver.common.Json;
import com.pulseweaver.service.PushService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class PushController {
    private final PushService pushService;

    public PushController(PushService pushService) {
        this.pushService = pushService;
    }

    @GetMapping("/push-jobs")
    public ApiResponse<List<Map<String, Object>>> listJobs() { return ApiResponse.ok(pushService.listJobs()); }

    @PostMapping("/push-jobs")
    public ApiResponse<Map<String, Object>> createJob(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pushService.createJob(body));
    }

    @PutMapping("/push-jobs/{id}")
    public ApiResponse<Map<String, Object>> updateJob(@PathVariable long id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pushService.updateJob(id, body));
    }

    @DeleteMapping("/push-jobs/{id}")
    public ApiResponse<Map<String, Object>> deleteJob(@PathVariable long id) {
        pushService.deleteJob(id);
        return ApiResponse.ok(Map.of("deleted", id));
    }

    @PostMapping("/push-jobs/{id}/toggle")
    public ApiResponse<Map<String, Object>> toggleJob(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        Boolean enabled = body != null && body.containsKey("enabled") ? Json.bool(body.get("enabled"), true) : null;
        return ApiResponse.ok(pushService.toggleJob(id, enabled));
    }

    @PostMapping("/push-jobs/{id}/preview")
    public ApiResponse<Map<String, Object>> previewJob(@PathVariable long id) {
        return ApiResponse.ok(pushService.previewJob(id));
    }

    @PostMapping("/push-jobs/{id}/trigger-now")
    public ApiResponse<Map<String, Object>> triggerNow(@PathVariable long id, @RequestBody(required = false) Map<String, Object> body) {
        boolean force = body != null && Json.bool(body.get("force"), false);
        return ApiResponse.ok(pushService.triggerNow(id, force));
    }

    @PostMapping("/push-jobs/validate-cron")
    public ApiResponse<Map<String, Object>> validateCron(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pushService.validateCronInfo(Json.str(body.get("cronExpr"), "")));
    }

    @GetMapping("/push-deliveries")
    public ApiResponse<List<Map<String, Object>>> deliveries(@RequestParam(required = false) Long jobId,
                                                             @RequestParam(required = false) String status,
                                                             @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(pushService.listDeliveries(jobId, status, limit));
    }

    @PostMapping("/push-deliveries/{id}/retry")
    public ApiResponse<Map<String, Object>> retry(@PathVariable long id) {
        return ApiResponse.ok(pushService.retryDelivery(id));
    }
}
