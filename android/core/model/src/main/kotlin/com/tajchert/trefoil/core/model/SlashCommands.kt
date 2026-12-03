/* Slash command and skill catalog models adapted from T3 Code packages/contracts/src/server.ts (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.core.model

/** One provider-advertised slash command (e.g. `/compact`, `/usage`, `/plan`). */
data class ProviderSlashCommand(
    val name: String,
    val description: String? = null,
    val inputHint: String? = null,
)

/** One provider-advertised skill invocable from the composer (`$skill-name`). */
data class ProviderSkill(
    val name: String,
    val description: String? = null,
    val shortDescription: String? = null,
    val displayName: String? = null,
    val scope: String? = null,
    val userInvocable: Boolean = true,
)

/** Slash commands and user-invocable skills advertised by one provider instance. */
data class ProviderCommandCatalog(
    val slashCommands: List<ProviderSlashCommand> = emptyList(),
    val skills: List<ProviderSkill> = emptyList(),
)
