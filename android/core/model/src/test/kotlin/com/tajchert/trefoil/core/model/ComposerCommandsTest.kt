package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerCommandsTest {
    private fun trigger(textWithCaret: String): ComposerTrigger? {
        val cursor = textWithCaret.indexOf('|')
        return detectComposerTrigger(textWithCaret.removeRange(cursor, cursor + 1), cursor)
    }

    @Test fun slashTriggersAtStartAndMidMessage() {
        assertEquals(ComposerTrigger(ComposerTriggerKind.Slash, "", 0, 1), trigger("/|"))
        assertEquals(ComposerTrigger(ComposerTriggerKind.Slash, "mo", 0, 3), trigger("/mo|"))
        assertEquals(ComposerTrigger(ComposerTriggerKind.Slash, "rev", 6, 10), trigger("hello /rev|"))
        assertEquals(ComposerTrigger(ComposerTriggerKind.Slash, "x", 5, 7), trigger("line\n/x|"))
        // The token ends at the caret, even with more of the word after it.
        assertEquals(ComposerTrigger(ComposerTriggerKind.Slash, "co", 0, 3), trigger("/co|mpact"))
    }

    @Test fun pathsAreNotSlashTriggers() {
        assertNull(trigger("/src/ma|"))
        assertNull(trigger("/src|/main.kt"))
        assertNull(trigger("/a\\b|"))
        assertNull(trigger("open ./src|"))
        assertNull(trigger("a/b|"))
        assertNull(trigger("hello|"))
        assertNull(trigger("|"))
        assertNull(trigger("/x |"))
    }

    @Test fun skillTriggersOnDollarAndCurrencySymbolsButNotAmounts() {
        assertEquals(ComposerTrigger(ComposerTriggerKind.Skill, "", 0, 1), trigger("$|"))
        assertEquals(ComposerTrigger(ComposerTriggerKind.Skill, "rev", 4, 8), trigger("use \$rev|"))
        assertEquals(ComposerTrigger(ComposerTriggerKind.Skill, "deploy", 0, 7), trigger("€deploy|"))
        assertEquals(ComposerTrigger(ComposerTriggerKind.Skill, "x5", 0, 3), trigger("£x5|"))
        for (amount in listOf("$5|", "costs $10|", "€9.99|", "$10k|", "$10k.|", "$1,000|", "$.5|", "$2e6|", "$5)|", "¥100!|")) {
            assertNull(amount, trigger(amount))
        }
        assertTrue(isCurrencyAmountQuery("10k"))
        for (amount in listOf("40mn", "1.2bn", "3tn", "١٠٠", "١٫٥", "５0", "5-10", "5–$10", "20/mo", "5+", "15%", "10k…", "9’")) {
            assertTrue(amount, isCurrencyAmountQuery(amount))
        }
        assertFalse(isCurrencyAmountQuery("1password"))
        assertFalse(isCurrencyAmountQuery("10kb"))
        assertFalse(isCurrencyAmountQuery(""))
    }

    @Test fun localRatesAndSecondPricesAreNotSkills() {
        for (amount in listOf("₹२०/माह|", "¥5+税|", "￥99/月|", "costs \$3/\$15|", "costs \$3/\$|", "£1,200/\$1,500|")) assertNull(amount, trigger(amount))
    }

    @Test fun noTriggerInsideMarkdownCode() {
        assertNull(trigger("run ` /comp|`"))
        assertNull(trigger("run `` a`b /x| `` now"))
        assertNull(trigger("```\n/comp|\n```"))
        assertNull(trigger("~~~sh\n\$sk|\n~~~"))
        // A fence still being typed counts as code, the caret at the very end included.
        assertNull(trigger("```\n/comp|"))
        // After the span or fence closes, triggers work again.
        assertEquals(ComposerTriggerKind.Slash, trigger("`code` /x|")?.kind)
        assertEquals(ComposerTriggerKind.Slash, trigger("```\ncode\n```\n/x|")?.kind)
        // An unclosed backtick is literal.
        assertEquals(ComposerTriggerKind.Slash, trigger("` /x|")?.kind)
        // A token that starts with the backtick is no trigger at all.
        assertNull(trigger("`/x|"))
        // A span does not cross a blank line.
        assertEquals(ComposerTriggerKind.Slash, trigger("`a\n\n/x| `")?.kind)
    }

    @Test fun cursorIsClamped() {
        assertEquals(ComposerTrigger(ComposerTriggerKind.Slash, "a", 0, 2), detectComposerTrigger("/a", 99))
        assertNull(detectComposerTrigger("/a", -1))
    }

    private val commands = listOf(
        ProviderSlashCommand("compact", "Compact the conversation"),
        ProviderSlashCommand("feedback"),
        ProviderSlashCommand("review", inputHint = "branch"),
        ProviderSlashCommand("deploy"),
        ProviderSlashCommand("init"),
    )
    private val skills = listOf(
        ProviderSkill("deploy", "/repo/.claude/skills/deploy/SKILL.md", scope = "project", description = "Ship it"),
        ProviderSkill("review-pr", "/home/.claude/skills/review-pr/SKILL.md", displayName = "Review PR", scope = "user"),
        ProviderSkill("hidden", "/x", enabled = false),
        ProviderSkill("agent-only", "/x", userInvocable = false),
        ProviderSkill("Deploy", "/other/deploy", scope = "user"),
        ProviderSkill("lint", "/x", shortDescription = "Check review style"),
    )
    private val catalog = ProviderCommandCatalog("claude", "/repo", commands, skills)
    private val start = ComposerMenuContext(atMessageStart = true, hasConversation = true, hasThread = true, driver = "claudeAgent", offersSideChat = true)

    private fun slash(query: String, rangeStart: Int = 0) = ComposerTrigger(ComposerTriggerKind.Slash, query, rangeStart, rangeStart + query.length + 1)
    private fun keys(items: List<ComposerMenuItem>) = items.map { it.key }

    @Test fun slashMenuOrderAtMessageStart() {
        assertEquals(
            listOf("cmd:model", "cmd:side", "cmd:btw", "pcmd:compact", "pcmd:feedback", "pcmd:review", "pcmd:init", "skill:deploy", "skill:review-pr", "skill:lint"),
            keys(composerMenuItems(slash(""), catalog, start)),
        )
    }

    @Test fun slashMenuFiltersByQueryCaseInsensitively() {
        assertEquals(listOf("cmd:model"), keys(composerMenuItems(slash("MOD"), catalog, start)))
        assertEquals(listOf("cmd:side"), keys(composerMenuItems(slash("si"), catalog, start)))
        // "review" matches the command and both review skills (name prefix, then short description).
        assertEquals(listOf("pcmd:review", "skill:review-pr", "skill:lint"), keys(composerMenuItems(slash("review"), catalog, start)))
    }

    @Test fun sideChatRowsOnlyWhereSideChatsAreOffered() {
        val none = keys(composerMenuItems(slash(""), catalog, start.copy(offersSideChat = false)))
        assertFalse("cmd:side" in none)
        assertFalse("cmd:btw" in none)
        assertEquals(listOf("cmd:btw"), keys(composerMenuItems(slash("bt"), catalog, start)))
    }

    @Test fun modelRowOnlyWhileThePickerCanOpen() {
        assertEquals(emptyList<String>(), keys(composerMenuItems(slash("mod"), catalog, start.copy(offersModel = false))))
        assertEquals(listOf("cmd:model"), keys(composerMenuItems(slash("mod"), catalog, start)))
    }

    @Test fun aSupplementaryCurrencySigilTriggersAndASplitSurrogateDoesNot() {
        val wancho = String(Character.toChars(0x1E2FF)) // WANCHO NGUN SIGN, category Sc, outside the BMP
        assertEquals(ComposerTrigger(ComposerTriggerKind.Skill, "pdf", 0, 5), detectComposerTrigger("${wancho}pdf", 5))
        assertNull(detectComposerTrigger("${wancho}5", 3))
        // Caret between the two halves of the pair.
        assertNull(detectComposerTrigger("${wancho}pdf", 1))
        assertNull(detectComposerTrigger("/a\uD83D\uDE00", 3))
        assertEquals(listOf("skill:deploy"), keys(composerMenuItems(ComposerTrigger(ComposerTriggerKind.Skill, "${wancho}dep", 0, 6), catalog, start)))
    }

    @Test fun commandsOnlyAtMessageStartButSkillsEverywhere() {
        val mid = start.copy(atMessageStart = false)
        assertEquals(listOf("cmd:model", "skill:deploy", "skill:review-pr", "skill:lint"), keys(composerMenuItems(slash("", 6), catalog, mid)))
    }

    @Test fun skipRules() {
        val noConversation = composerMenuItems(slash(""), catalog, start.copy(hasConversation = false))
        assertFalse("pcmd:compact" in keys(noConversation))
        val codexDraft = composerMenuItems(slash(""), catalog, start.copy(hasThread = false, driver = "codex"))
        assertFalse("pcmd:feedback" in keys(codexDraft))
        assertTrue("pcmd:feedback" in keys(composerMenuItems(slash(""), catalog, start.copy(hasThread = false))))
        // `deploy` is also a user-invocable skill, so only the skill row stands for it.
        assertFalse("pcmd:deploy" in keys(composerMenuItems(slash(""), catalog, start)))
        // A command named like a disabled or agent-only skill stays.
        val withHidden = catalog.copy(slashCommands = listOf(ProviderSlashCommand("hidden"), ProviderSlashCommand("agent-only")))
        assertEquals(listOf("pcmd:hidden", "pcmd:agent-only"), keys(composerMenuItems(slash(""), withHidden, start)).filter { it.startsWith("pcmd:") })
    }

    @Test fun skillFilterDedupesAndRanks() {
        val items = composerMenuItems(slash("dep"), catalog, start)
        // Disabled and agent-only skills are hidden, and the second "Deploy" is a duplicate name.
        assertEquals(listOf("skill:deploy"), keys(items).filter { it.startsWith("skill:") })
        // `skill` and `skill:` narrow to skills only (commands still match their own names).
        assertEquals(listOf("skill:deploy", "skill:review-pr", "skill:lint"), keys(composerMenuItems(slash("skill"), catalog, start)))
        assertEquals(listOf("skill:review-pr", "skill:lint"), keys(composerMenuItems(slash("skill:rev"), catalog, start)))
        // Name prefix beats display-name boundary beats description.
        val ranked = ProviderCommandCatalog("c", "/", emptyList(), listOf(
            ProviderSkill("zeta", "/", description = "go fast"),
            ProviderSkill("x", "/", displayName = "Run go"),
            ProviderSkill("gopher", "/"),
        ))
        assertEquals(listOf("skill:gopher", "skill:x", "skill:zeta"), keys(composerMenuItems(slash("go"), ranked, start.copy(atMessageStart = false))))
    }

    @Test fun nullCatalogStillOffersLocalCommands() {
        assertEquals(listOf("cmd:model", "cmd:side", "cmd:btw"), keys(composerMenuItems(slash(""), null, start)))
        assertEquals(emptyList<String>(), keys(composerMenuItems(ComposerTrigger(ComposerTriggerKind.Skill, "", 0, 1), null, start)))
    }

    @Test fun skillMenuRanksWithFuzzyAndCapsAtTwenty() {
        val skillTrigger = { q: String -> ComposerTrigger(ComposerTriggerKind.Skill, q, 0, q.length + 1) }
        assertEquals(listOf("skill:deploy", "skill:review-pr", "skill:lint"), keys(composerMenuItems(skillTrigger(""), catalog, start)))
        assertEquals(listOf("skill:review-pr", "skill:lint"), keys(composerMenuItems(skillTrigger("rev"), catalog, start)))
        // Fuzzy subsequence on the name.
        assertEquals(listOf("skill:deploy"), keys(composerMenuItems(skillTrigger("dpy"), catalog, start)))
        val many = ProviderCommandCatalog("c", "/", emptyList(), (1..30).map { ProviderSkill("skill-%02d".format(it), "/") })
        assertEquals(20, composerMenuItems(skillTrigger(""), many, start).size)
        assertEquals(20, composerMenuItems(skillTrigger("skill"), many, start).size)
        // Equal scores fall back to the label.
        assertEquals("skill:skill-01", composerMenuItems(skillTrigger("skill"), many, start).first().key)
    }

    @Test fun sourceKinds() {
        assertEquals(SkillSourceKind.App, ProviderSkill("a", "/home/u/.codex/plugins/x/SKILL.md", scope = "user").sourceKind())
        assertEquals(SkillSourceKind.App, ProviderSkill("a", "C:\\u\\.agents\\plugins\\x\\SKILL.md").sourceKind())
        assertEquals(SkillSourceKind.Project, ProviderSkill("a", "/", scope = "Repo").sourceKind())
        assertEquals(SkillSourceKind.Project, ProviderSkill("a", "/", scope = "workspace").sourceKind())
        assertEquals(SkillSourceKind.Personal, ProviderSkill("a", "/", scope = " user ").sourceKind())
        assertEquals(SkillSourceKind.System, ProviderSkill("a", "/", scope = "system").sourceKind())
        assertEquals(SkillSourceKind.Other, ProviderSkill("a", "/").sourceKind())
        assertEquals(SkillSourceKind.Other, ProviderSkill("a", "/", scope = "admin").sourceKind())
    }

    @Test fun selectionInsertsAndAbsorbsOneTrailingSpace() {
        val command = ComposerMenuItem.Command(ProviderSlashCommand("review"))
        assertEquals(ComposerMenuSelection("/review ", 8), applyComposerMenuSelection("/rev", slash("rev"), command))
        assertEquals(ComposerMenuSelection("/review main", 8), applyComposerMenuSelection("/rev main", slash("rev"), command))
        assertEquals(ComposerMenuSelection("/review  main", 8), applyComposerMenuSelection("/rev  main", slash("rev"), command))
        val skill = ComposerMenuItem.Skill(ProviderSkill("deploy", "/"))
        assertEquals(ComposerMenuSelection("go \$deploy now", 11), applyComposerMenuSelection("go /de now", slash("de", 3), skill))
        assertEquals(ComposerMenuSelection("\$deploy ", 8), applyComposerMenuSelection("€de", ComposerTrigger(ComposerTriggerKind.Skill, "de", 0, 3), skill))
        assertEquals(ComposerMenuSelection("/btw ", 5), applyComposerMenuSelection("/b", slash("b"), ComposerMenuItem.SideChat("btw")))
        // The token ends at the caret: the rest of the word stays.
        assertEquals(ComposerMenuSelection("/side compact", 6), applyComposerMenuSelection("/sicompact", ComposerTrigger(ComposerTriggerKind.Slash, "si", 0, 3), ComposerMenuItem.SideChat("side")))
    }

    @Test fun modelSelectionRemovesTriggerAndOpensPicker() {
        assertEquals(ComposerMenuSelection("fix  this", 4, openModelPicker = true), applyComposerMenuSelection("fix /mo this", slash("mo", 4), ComposerMenuItem.Model))
        assertEquals(ComposerMenuSelection("", 0, openModelPicker = true), applyComposerMenuSelection("/m", slash("m"), ComposerMenuItem.Model))
    }

    @Test fun forkIsOfferedOnlyWhereItCanRunAndTheProvidersOwnIsHidden() {
        val catalog = ProviderCommandCatalog("codex", "/repo", listOf(ProviderSlashCommand("fork"), ProviderSlashCommand("Fork ")), emptyList())
        fun keys(offers: Boolean) = composerMenuItems(slash("fo"), catalog, ComposerMenuContext(atMessageStart = true, hasConversation = true, hasThread = true, driver = "codex", offersModel = false, offersFork = offers)).map { it.key }
        assertEquals(listOf("cmd:fork"), keys(true))
        assertEquals(emptyList<String>(), keys(false))
        assertEquals(ComposerMenuSelection("", 0, fork = true), applyComposerMenuSelection("/fo", slash("fo"), ComposerMenuItem.Fork))
        assertEquals(ComposerMenuSelection("keep  this", 5, fork = true), applyComposerMenuSelection("keep /fo this", slash("fo", 5), ComposerMenuItem.Fork))
    }

    @Test fun forkIsACommandOnlyAsTheWholeMessage() {
        assertTrue(isForkCommand("/fork")); assertTrue(isForkCommand("  /Fork\n"))
        assertFalse(isForkCommand("/fork now")); assertFalse(isForkCommand("fork")); assertFalse(isForkCommand("/forks"))
    }

    @Test fun selectionClampsStaleRanges() {
        val result = applyComposerMenuSelection("/r", ComposerTrigger(ComposerTriggerKind.Slash, "rev", 0, 9), ComposerMenuItem.Command(ProviderSlashCommand("review")))
        assertEquals(ComposerMenuSelection("/review ", 8), result)
    }

    @Test fun skillNamesAndLabelsMatchFuzzily() {
        assertNotNull(scoreSlashSkillQuery(ProviderSkill("code-review", "/"), "cdrv"))
        val label = ProviderSkill("x", "/", displayName = "Code Review")
        assertNotNull(scoreSlashSkillQuery(label, "cdrv"))
        assertTrue(scoreSlashSkillQuery(ProviderSkill("code-review", "/"), "cdrv")!! >= 100)
        assertTrue(scoreSlashSkillQuery(label, "cdrv")!! >= 110)
    }

    @Test fun slashSearchIgnoresLatinAccents() {
        val accented = ProviderCommandCatalog(
            "claude", "/repo", listOf(ProviderSlashCommand("résumé")),
            listOf(
                ProviderSkill("redaction", "/a", description = "Rédige un résumé détaillé"),
                ProviderSkill("zolc", "/b", displayName = "Żółć".let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFD) }),
                ProviderSkill("short", "/c", shortDescription = "Vérifie le code"),
            ),
        )
        fun keys(query: String) = keys(composerMenuItems(slash(query), accented, start.copy(offersModel = false, offersSideChat = false)))
        assertEquals(listOf("pcmd:résumé", "skill:redaction"), keys("resume"))
        assertEquals(listOf("skill:redaction"), keys("redige"))
        assertEquals(listOf("skill:zolc"), keys("zolc"))
        assertEquals(listOf("skill:zolc"), keys("ŻÓŁ"))
        assertEquals(listOf("skill:short"), keys("verifie"))
        // Marks on other scripts still count.
        assertNull(scoreSlashSkillQuery(ProviderSkill("a", "/", description = "ゲ"), "ケ"))
        assertNotNull(scoreSlashSkillQuery(ProviderSkill("a", "/", description = "ΟΔΟΣ"), "οδος"))
    }

    @Test fun curlyApostrophesMatchStraightOnes() {
        val named = ProviderCommandCatalog("claude", "/repo", listOf(ProviderSlashCommand("dad's")),
            listOf(ProviderSkill("notes", "/a", description = "Read Dad\u2019s notes")))
        val typed = start.copy(offersModel = false, offersSideChat = false)
        assertEquals(listOf("pcmd:dad's", "skill:notes"), keys(composerMenuItems(slash("dad\u2019s"), named, typed)))
        assertEquals(listOf("skill:notes"), keys(composerMenuItems(ComposerTrigger(ComposerTriggerKind.Skill, "dad's", 0, 6), named, typed)))
    }

    @Test fun skillReloadCommandsAreRecognised() {
        listOf("/reload-skills", " /Reload-Plugins\n").forEach { assertTrue(it, isSkillReloadCommand(it)) }
        listOf("/reload", "please /reload-skills", "/reload-skills now").forEach { assertFalse(it, isSkillReloadCommand(it)) }
    }

    @Test fun anExactNameTypedWithAccentsStillRanksFirst() {
        val twins = ProviderCommandCatalog(
            "claude", "/repo", listOf(ProviderSlashCommand("resume"), ProviderSlashCommand("résumé")),
            listOf(ProviderSkill("cafe", "/a"), ProviderSkill("café", "/b")),
        )
        fun keys(query: String) = keys(composerMenuItems(slash(query), twins, start.copy(offersModel = false, offersSideChat = false)))
        assertEquals(listOf("pcmd:résumé", "pcmd:resume"), keys("Résumé"))
        assertEquals(listOf("pcmd:resume", "pcmd:résumé"), keys("resume"))
        assertEquals(listOf("skill:café", "skill:cafe"), keys("café"))
        assertEquals(listOf("skill:cafe", "skill:café"), keys("cafe"))
        assertEquals(listOf("skill:café", "skill:cafe"), keys("skill:café"))
    }

    @Test fun scoringPrimitives() {
        assertEquals(0, scoreQueryMatch("go", "go", 0, 2))
        assertEquals(2 + 4, scoreQueryMatch("gopher", "go", 0, 2))
        assertEquals(4 + 4 * 2 + 4, scoreQueryMatch("run-go", "go", 0, 2, 4))
        assertNull(scoreQueryMatch("abc", "x", 0, 2, 4, 6))
        assertNull(scoreQueryMatch("", "x", 0))
        assertEquals(0, scoreSubsequenceMatch("abc", ""))
        assertNull(scoreSubsequenceMatch("abc", "ca"))
        assertEquals(0 + 1 * 3 + 1 + 1, scoreSubsequenceMatch("abc", "ac"))
        assertNull(scoreSlashSkillQuery(ProviderSkill("a", "/", enabled = false), ""))
    }
}
