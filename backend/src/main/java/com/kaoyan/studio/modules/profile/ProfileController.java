package com.kaoyan.studio.modules.profile;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.profile.entity.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@RestController
@RequestMapping("/api/profile")
public class ProfileController {
    private final ProfileService profileService;

    public ProfileController(ProfileService profileService) {
        this.profileService = profileService;
    }

    @GetMapping
    public ApiResult<Profile> mine() {
        return ApiResult.ok(profileService.getMine());
    }

    @GetMapping("/center")
    public ApiResult<Map<String, Object>> center() {
        return ApiResult.ok(profileService.getCenter());
    }

    @PutMapping
    public ApiResult<Map<String, Object>> save(@RequestBody Map<String, Object> body) {
        return ApiResult.ok(profileService.saveMine(body));
    }

    @PostMapping("/avatar")
    public ApiResult<Map<String, Object>> uploadAvatar(@RequestParam("file") MultipartFile file) {
        return ApiResult.ok(Map.of("avatarUrl", profileService.saveAvatar(file)));
    }

    @DeleteMapping("/avatar")
    public ApiResult<Void> clearAvatar() {
        profileService.clearAvatar();
        return ApiResult.ok();
    }
}
