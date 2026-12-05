package com.arthur.jdragresume.dto.browser;

public record CollectTicketVerifyResponse(
        boolean valid,
        String taskId,
        String action
) {
}
