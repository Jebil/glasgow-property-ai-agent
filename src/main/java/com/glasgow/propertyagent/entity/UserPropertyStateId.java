package com.glasgow.propertyagent.entity;

import com.glasgow.propertyagent.security.CurrentUser;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * Composite primary key (user_id, listing_id) for strictly private per-user property state.
 */
@Data
@NoArgsConstructor
public class UserPropertyStateId implements Serializable {

    private String userId = CurrentUser.LOCAL_ADMIN_ID;
    private String listingId;

    public UserPropertyStateId(String userId, String listingId) {
        this.userId = (userId == null || userId.isBlank()) ? CurrentUser.LOCAL_ADMIN_ID : userId;
        this.listingId = listingId;
    }
}
