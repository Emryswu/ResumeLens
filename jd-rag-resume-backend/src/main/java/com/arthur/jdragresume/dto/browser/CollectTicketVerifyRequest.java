package com.arthur.jdragresume.dto.browser;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CollectTicketVerifyRequest(
        @NotBlank @Size(max = 100) String taskId,
        @NotBlank @Size(max = 64) String action,
        @NotBlank @Size(max = 256) String ticket
) {
}
