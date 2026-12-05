package com.arthur.jdragresume.dto.auth;

import com.arthur.jdragresume.common.Utf8MaxBytes;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(
        @NotBlank @Size(max = 64) String username,
        @NotBlank @Size(min = 6, max = 72) @Utf8MaxBytes(72) String password
) {
}
