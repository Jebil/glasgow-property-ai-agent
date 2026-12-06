package com.glasgow.propertyagent.entity;

import com.glasgow.propertyagent.security.CurrentUser;

import java.io.Serializable;
import java.util.Objects;

/**
 * Composite primary key (user_id, listing_id) for strictly private per-user property state.
 */
public class UserPropertyStateId implements Serializable {

    private String userId = CurrentUser.LOCAL_ADMIN_ID;
    private String listingId;

    public UserPropertyStateId() {}

    public UserPropertyStateId(String userId, String listingId) {
        this.userId = (userId == null || userId.isBlank()) ? CurrentUser.LOCAL_ADMIN_ID : userId;
        this.listingId = listingId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getListingId() {
        return listingId;
    }

    public void setListingId(String listingId) {
        this.listingId = listingId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof UserPropertyStateId that)) return false;
        return Objects.equals(userId, that.userId) && Objects.equals(listingId, that.listingId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(userId, listingId);
    }
}
