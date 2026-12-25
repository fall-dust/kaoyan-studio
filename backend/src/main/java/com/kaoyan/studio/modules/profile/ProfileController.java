package com.kaoyan.studio.modules.profile;

import com.kaoyan.studio.common.ApiResult;
import com.kaoyan.studio.modules.profile.entity.Profile;
import org.springframework.web.bind.annotation.*;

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

    @PutMapping
    public ApiResult<Profile> save(@RequestBody Profile body) {
        return ApiResult.ok(profileService.saveMine(body));
    }
}
