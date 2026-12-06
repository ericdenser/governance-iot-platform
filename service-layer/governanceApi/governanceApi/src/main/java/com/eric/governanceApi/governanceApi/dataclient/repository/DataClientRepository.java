package com.eric.governanceApi.governanceApi.dataclient.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.eric.governanceApi.governanceApi.dataclient.domain.DataClient;

public interface DataClientRepository extends JpaRepository<DataClient, Long> {

    Optional<DataClient> findByClientId(String clientId);

    boolean existsByNameAndEnabledTrue(String name);

    List<DataClient> findAllByOrderByCreatedAtDesc();

    // (service account sub, group UUID) of every active client
    @Query("SELECT c.serviceAccountSub, g.group.groupId FROM DataClient c JOIN c.groups g WHERE c.enabled = true")
    List<Object[]> findActiveScopes();
}
