package com.surprising.wallet.common.approval;

import java.time.Instant;
import java.util.UUID;

public record SigningGrant(UUID id,UUID tenantId,UUID slotId,UUID sessionId,
        SigningAuthorization.Proof proof,Instant issuedAt,Instant expiresAt) { }
