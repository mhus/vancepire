package de.mhus.vance.api.roles;

import de.mhus.vance.api.annotations.GenerateTypeScript;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Body of {@code PUT /brain/{tenant}/admin/roles/projects/{project}}: make a user a member. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@GenerateTypeScript("roles")
public class ProjectRoleSetRequest {

    @NotBlank
    private String subjectId;

    @NotNull
    private ProjectRole role;
}
