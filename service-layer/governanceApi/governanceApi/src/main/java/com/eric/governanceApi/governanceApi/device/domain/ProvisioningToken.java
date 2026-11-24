package com.eric.governanceApi.governanceApi.device.domain;

import com.eric.governanceApi.governanceApi.shared.persistence.AuthoredEntity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "provisioning_tokens")
@Getter
@Setter
@NoArgsConstructor
public class ProvisioningToken extends AuthoredEntity {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String token; // UUID

    @Column(nullable = false)
    private boolean used = false;

    @Column(name = "expires_at")
    private Instant exp;

    @Column(name = "issued_at")
    private Instant iat;

    @OneToOne
    @JoinColumn(name = "device_id")
    private Device device;


    public void validate() {
        if (this.used) {
            throw new SecurityException("Token already used.");
            
        }
        if (this.exp.isBefore(Instant.now())) {
            throw new SecurityException("Token expired.");
        }
    }

    public ProvisioningToken(Device device, int lifeTimeInSeconds) {
        this.device = device;
        this.token = UUID.randomUUID().toString().replace("-", "");
        this.iat = Instant.now();
        this.exp = this.iat.plusSeconds(lifeTimeInSeconds);
    }
}
