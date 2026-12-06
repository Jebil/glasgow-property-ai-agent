package com.glasgow.propertyagent.repository;

import com.glasgow.propertyagent.entity.UserPropertyCommentEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserPropertyCommentRepository extends JpaRepository<UserPropertyCommentEntity, Long> {

    interface CommentCountProjection {
        String getListingId();
        long getCommentCount();
    }

    List<UserPropertyCommentEntity> findByUserIdAndListingIdOrderByCreatedAtDescIdDesc(String userId, String listingId);

    Optional<UserPropertyCommentEntity> findByIdAndUserIdAndListingId(Long id, String userId, String listingId);

    @Query("""
        SELECT c.listingId AS listingId, COUNT(c) AS commentCount
        FROM UserPropertyCommentEntity c
        WHERE c.userId = :userId AND c.listingId IN :listingIds
        GROUP BY c.listingId
        """)
    List<CommentCountProjection> countByUserIdAndListingIdIn(
        @Param("userId") String userId,
        @Param("listingIds") Collection<String> listingIds
    );
}
