package com.kaoyan.studio.modules.profile;

import com.kaoyan.studio.common.CurrentUser;
import com.kaoyan.studio.modules.profile.entity.Profile;
import com.kaoyan.studio.modules.profile.mapper.ProfileMapper;
import org.springframework.stereotype.Service;

@Service
public class ProfileService {
    private final ProfileMapper mapper;

    public ProfileService(ProfileMapper mapper) {
        this.mapper = mapper;
    }

    public Profile getMine() {
        String uid = CurrentUser.uid();
        Profile p = mapper.selectById(uid);
        if (p == null) {
            p = new Profile();
            p.setUserId(uid);
            p.setName(CurrentUser.principalOrNull() == null ? "" : CurrentUser.principalOrNull().getDisplayName());
            mapper.insert(p);
        }
        return p;
    }

    public Profile saveMine(Profile body) {
        body.setUserId(CurrentUser.uid());
        mapper.updateById(body);
        Profile exist = mapper.selectById(body.getUserId());
        if (exist == null) mapper.insert(body);
        return mapper.selectById(body.getUserId());
    }
}