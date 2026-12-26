package com.tajchert.trefoil.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandLabelTest {
    private fun assertLabel(command: String, text: String, action: CommandAction) = assertEquals(command, CommandLabel(text, action), commandLabel(command))
    private fun assertRead(command: String, text: String) = assertLabel(command, text, CommandAction.Read)
    private fun assertSearch(command: String, text: String) = assertLabel(command, text, CommandAction.Search)
    private fun assertRan(command: String, text: String) = assertLabel(command, text, CommandAction.Run)
    private fun assertUnclear(command: String) = assertNull(command, commandLabel(command))

    @Test fun plainReadsNameTheirFiles() {
        assertRead("cat ~/.local/bin/droidsim", "Read droidsim")
        assertRead("cd /x && sed -n 90,200p a/B.kt", "Read B.kt")
        assertRead("sed -n '1,5p;9q' a.kt", "Read a.kt")
        assertRead("cat a.txt b.txt", "Read a.txt and b.txt")
        assertRead("cat a b c d", "Read 4 files")
        assertRead("cat x/a y/a", "Read 2 files")
        assertRead("cat logs/*.txt", "Read files")
        assertRead("cat a.log | tail -5", "Read a.log")
        assertRead("head -n 20 a.log | sort -k 2 | uniq -c", "Read a.log")
        assertRead("cat < notes.md", "Read notes.md")
        assertRead("cat a.txt 2>/dev/null || true", "Read a.txt")
        assertRead("cat a.txt 2>&1; echo ---; cat b.txt", "Read a.txt and b.txt")
        assertRead("cat \"\$DIR/My File.md\"", "Read My File.md")
        assertRead("timeout 5 cat a.txt # note", "Read a.txt")
    }

    @Test fun searchesShowPatternAndSingleFile() {
        assertSearch("S=/tmp/q; cd \$S/out; grep -E 'chzip' launch.csv", "Searched “chzip” in launch.csv")
        assertSearch("rg -n foo src test", "Searched “foo”")
        assertSearch("grep -rn foo . | grep -v test | head -5", "Searched “foo”")
        assertSearch("grep -rn --include='*.kt' 'end\$' src", "Searched “end\$” in src")
        assertSearch("grep foo a.txt; grep bar a.txt", "Searched “foo” and “bar” in a.txt")
        assertSearch("rg a x; rg b y; rg c z", "Searched code 3 times")
        assertSearch("find . -type f -name '*.kt'", "Searched “*.kt”")
        assertSearch("grep -v foo a.txt", "Searched a.txt")
        assertSearch("grep \"\$WORD\" a.txt", "Searched a.txt")
    }

    @Test fun otherCommandsNameProgramAndSubcommand() {
        assertRan("./gradlew :app:assembleDebug --quiet", "Ran gradlew :app:assembleDebug")
        assertRan("./gradlew -q --console plain :app:test --tests '*Foo'", "Ran gradlew :app:test")
        assertRan("git -C /x diff --stat", "Ran git diff")
        assertRan("git grep foo", "Ran git grep")
        assertRan("sips -Z 700 a.png; python3 -c \"x\"", "Ran sips and python3")
        assertRan("a; b; c; d", "Ran a, b and 2 more")
        assertRan("zsh -lc 'ls -la'", "Listed files")
        assertRan("echo hi", "Ran echo")
        assertRan("mkdir -p out && make", "Ran make")
        assertRan("echo x | grep x", "Ran grep")
    }

    @Test fun commandsThatMayWriteAreNeverReadsOrSearches() {
        listOf(
            "cat a > b", "cat a >> b", "cat a >| b", "cat a &> b", "cat a >& b", "cat a > \"\$OUT\"", "cat a | sh", "cat a | tee b", "cat a | sudo tee b",
            "sed -i s/a/b/ f", "sed -i '' 1d f", "sed -n -i 1p f", "sed --in-place 1d f", "sed 'w out' f", "sed -n '1w out' f", "sed \"\$S\" f", "sed 1e f",
            "find . -delete", "find . -name '*.o' -delete", "find . -name x -exec rm {} +", "find . -name x -fprint out", "find . -name x | xargs rm",
            "cat list | xargs cat", "grep -l x src/* | xargs sed -i s/x/y/", "rg --pre ./tool foo", "rg --files", "rg foo > out.txt", "grep foo a.txt | sort -o a.txt",
            "cat a | sort -uo b", "cat a | uniq - b", "cat <(make)", "cat a > >(sh)", "cat \$(make list)", "grep `make` a", "cat a; rm b", "cat a & rm b", "cat a && mkdir b",
            "if cat a; then rm a; fi", "cat a || cat b", "source env.sh; cat a", "eval x; cat a", "nohup cat a", "cat /dev/urandom", "cat 1<>f", "cat f; echo \"\${a:-'}\" > out; echo \"it's}\"",
        ).forEach { command ->
            assertEquals(command, CommandAction.Run, commandLabel(command)?.action)
        }
        assertRan("cat a > b", "Ran cat")
        assertRan("cat a | sh", "Ran cat and sh")
        assertRan("cat a | tee b", "Ran cat and tee")
        assertRan("sed -i s/a/b/ f", "Ran sed")
        assertRan("find . -delete", "Ran find")
        assertRan("find . -name x | xargs -0 -n 1 rm -f", "Ran find and rm")
    }

    @Test fun provenReadOnlyStepsCombine() {
        assertRead("cat a b; head -3 c; rg foo src", "Read 3 files and searched code")
        assertRead("cat x/a.txt x/b.txt && ls", "Read 2 files and listed files")
        assertRead("cd /x; pwd; date +%s; cat launch.csv; echo ---; ls -la out | head -5", "Read launch.csv and listed files")
        assertRead("ls; rg foo; cat a.txt", "Read a.txt, searched code and listed files")
        assertRead("cat a.txt | grep foo", "Read a.txt")
        assertSearch("rg foo src; ls src", "Searched code and listed files")
        assertSearch("find . -name '*.kt'; find . -type d", "Searched code and listed files")
        assertRan("ls", "Listed files")
        assertRan("find . -maxdepth 2 -type f | sort", "Listed files")
        assertRan("ls | grep foo", "Listed files")
    }

    @Test fun oneUnprovenStepKeepsAMixedCommandARun() {
        assertRan("cat a; ls; rm b", "Ran cat, ls and 1 more")
        assertRan("cat a; ls > out", "Ran cat and ls")
        assertRan("cat a; ls; echo x >> out", "Ran cat and ls")
        assertRan("cat a; ls 2> err", "Ran cat and ls")
        assertRead("cat a; ls 2>/dev/null", "Read a and listed files")
        assertRan("cat a; ls \$(rm b)", "Ran cat and ls")
        assertRan("cat a; find . -type f -delete", "Ran cat and find")
        assertRan("rg foo; ls | tee out", "Ran rg, ls and 1 more")
        assertRan("cat a; ls | xargs rm", "Ran cat, ls and 1 more")
        assertRan("ls || cat a", "Ran ls")
        assertRan("cat a; mkdir b; ls", "Ran cat and ls")
        assertRan("cat a; date 010100002030", "Ran cat and date")
        assertRan("cat a; date -s tomorrow", "Ran cat and date")
        assertRan("for d in a b; do ls \$d; done", "Ran ls")
    }

    @Test fun heredocWritesNameTheirFile() {
        assertRan("cat > out/merged.py <<'E'\nrm x\nE", "Wrote merged.py")
        assertRan("cat <<E >merged.py\nx\nE\n", "Wrote merged.py")
        assertRan("cat >> merged.py <<'E'\nx\nE", "Appended to merged.py")
        assertRan("cat > merged.py <<'E' && uv run merged.py\nx\nE", "Wrote merged.py and ran uv")
        assertRan("cat > merged.py <<'E'\nx\nE\nuv run a; make", "Wrote merged.py and ran uv and make")
        assertRan("mkdir -p o; cat > o/merged.py <<'E'\nx\nE\nuv run a; make; rm b", "Wrote merged.py and ran uv and 2 more")
        assertRan("cat > \"\$OUT\" <<E\nx\nE", "Wrote a file")
        assertRan("cat > \"\$OUT/a.py\" <<E\nx\nE", "Wrote a.py")
        assertRan("cat > 'token=hunter2' <<E\nx\nE", "Wrote a file")
        assertRan("cat > a <<E\nx\nE\ncat > b <<E\nx\nE\ncat >> c <<E\nx\nE", "Wrote 3 files")
        assertRan("cat > a <<E\nx\nE\ncat >> a <<E\nx\nE", "Wrote a")
        assertRan("cat > \$A <<E\nx\nE\ncat > \$B/b <<E\nx\nE", "Wrote files")
        assertRan("cat > a <<E 2>/dev/null\nx\nE\ncat b", "Wrote a and ran cat")
    }

    @Test fun otherHeredocRedirectionsAreNotWrites() {
        listOf("cat 2> a <<E", "cat > /dev/null <<E", "cat > a > b <<E", "cat > a >&2 <<E", "cat <> a <<E", "cat b > a <<E", "cat > a < b <<E", "xargs cat > a <<E", "cat < a <<E")
            .forEach { assertRan("$it\nx\nE", "Ran cat") }
        assertRan("cat a > b", "Ran cat")
        assertRan("python3 - > a <<E\nx\nE", "Ran python3")
        assertRan("[ -f a ] || cat > a <<E\nx\nE", "Ran cat")
        assertRan("if [ -f b ]; then cat > a <<E\nx\nE\nfi", "Ran cat")
        assertRan("for i in a b; do cat > c <<E\nx\nE\ndone", "Ran cat")
    }

    @Test fun failedCommandsNameOnlyPrograms() {
        fun failed(command: String, exitCode: Int?, text: String, action: CommandAction = CommandAction.Run) =
            assertEquals(command, CommandLabel(text, action), commandLabel(command, failed = true, exitCode = exitCode))
        failed("cat a.txt", 1, "Ran cat")
        failed("cat a.txt | tail -5", null, "Ran cat")
        failed("grep foo a.txt", 1, "Searched “foo” in a.txt", CommandAction.Search)
        failed("grep foo a.txt", 2, "Ran grep")
        failed("grep foo a.txt", null, "Ran grep")
        failed("cat a.txt; rg foo", 1, "Ran cat and rg")
        failed("rg foo; ls missing", 1, "Ran rg and ls")
        failed("find missing -name x", 1, "Ran find")
        failed("ls missing", 1, "Ran ls")
        failed("cat > a.py <<E\nx\nE", 1, "Ran cat")
        failed("cat > a.py <<E\nx\nE\nuv run a.py", 1, "Ran cat and uv")
        failed("make", 2, "Ran make")
    }

    @Test fun quotesInsideExpansionsFollowTheShell() {
        assertRan("cat f; echo \"\${a:-'}\" > out; echo \"it's}\"", "Ran cat")
        assertRan("make \"\${a%'\"'}\" && uv run", "Ran make and uv")
        assertRan("make \"\$(echo \${a:-'}'})\"; uv run", "Ran make and uv")
        assertRead("cat f; echo \"\${a:-it's}\"", "Read f")
    }

    @Test fun loopsAndConditionsNameThePrograms() {
        assertRan("for a in x y; do sips \$a; done", "Ran sips")
        assertRan("for ((i=0; i<3; i++)); do sips a; done", "Ran sips")
        assertRan("while read -r f; do cat \"\$f\"; done < list.txt", "Ran cat")
        assertRan("if [ -f a ]; then sips a; else rm b; fi; make", "Ran make")
        assertRan("[[ -f a && ( -n b || c > d ) ]] && sips a; make", "Ran make")
        assertRan("make || ./recover", "Ran make")
        assertRan("grep -q foo a.txt && ./deploy; make", "Ran grep and make")
        assertRan("(cd x && make); { ls; }", "Ran make and ls")
        assertUnclear("for a in x y; do sips \$a")
        assertUnclear("done")
        assertUnclear("case x in a) ls;; esac")
        assertUnclear("build() { make; }; build")
        assertUnclear("build () { make; }")
    }

    @Test fun heredocsAndSubstitutionsHideTheirContent() {
        assertRan("cat > f <<'EOF'\nrm -rf x; don't \$(\nEOF\nls", "Wrote f and ran ls")
        assertRan("cat <<-END | python3\n\tdone\n\tEND", "Ran cat and python3")
        assertRan("cat <<A <<B\none\nA\ntwo '\nB\nmake", "Ran cat and make")
        assertRan("git commit -m \"\$(cat <<'EOF'\nfix: don't (break\n\nEOF\n)\" && git status", "Ran git commit and git status")
        assertRan("python3 <<< 'print(1)'", "Ran python3")
        assertRan("sips \$(ls | grep ')') `date`", "Ran sips")
        assertRan("sips \"\${a:-\"b c\"}\" \$((1 << 2)); make", "Ran sips and make")
        assertUnclear("X=\$(curl https://example.com); echo \$X")
    }

    @Test fun unclearCommandsHaveNoLabel() {
        listOf("", "   ", "cd /x", "A=1", "echo 'open", "echo \"open", "cat \$(ls", "cat `ls", "cat \${a", "cat >", "cat a > ; ls", "\$TOOL run", "\"\$DIR\"", ")", "( ls", "# note")
            .forEach(::assertUnclear)
    }

    @Test fun prefixesAreSkippedOnlyWhenUnderstood() {
        assertRan("sudo -u me make", "Ran make")
        assertRan("env A=1 B=2 make", "Ran make")
        assertRan("timeout -k 5 60 make", "Ran make")
        assertRan("timeout --weird 60 make", "Ran timeout")
        assertRan("command -v rg && make", "Ran make")
        assertRan("sudo --prompt hunter2 make", "Ran sudo")
    }

    @Test fun optionValuesAndSecretsStayHidden() {
        listOf(
            "curl -H 'Authorization: Bearer hunter2' https://example.com", "TOKEN=hunter2 make", "export TOKEN=hunter2; make", "TOKEN='a\nhunter2' make",
            "git -c http.extraHeader=hunter2 push", "git --unknown hunter2 push", "gradle -Pkey=hunter2 build", "gradle -P hunter2 build", "gradle --unknown hunter2",
            "npm --token hunter2 publish", "docker login -p hunter2", "adb -s hunter2 shell", "gh hunter2", "env -S hunter2 make", "xargs --unknown hunter2 rm",
            "grep 'password=hunter2' a.txt", "rg 'sk-hunter2hunter2'", "rg -e hunter2 -f patterns", "rg 'hunter2hunter2hunter2'", "grep -A hunter2 x a.txt", "cat 'token=hunter2'",
        ).forEach { command ->
            val text = commandLabel(command)?.text
            assertTrue("$command -> $text", text != null && "hunter2" !in text)
        }
        assertRan("git -c http.extraHeader=x push", "Ran git push")
        assertRan("adb -s emulator-1 shell ls", "Ran adb shell")
    }

    @Test fun testBracketsEndAtAnOperator() {
        assertRan("[[ -d build ]]; rm -rf build; [[ -f log ]]\ncat log", "Ran rm and cat")
        assertRan("[[ -d build ]]&& rm -rf build", "Ran rm")
        assertRan("if [[ -f a ]]; then make; fi", "Ran make")
        assertRead("[[ -f a ]]; cat a", "Read a")
    }

    @Test fun nestedCommandsInWordsAreNeverHidden() {
        listOf(
            "grep foo =(rm -rf x)", "ls =(rm x)", "a=($(rm x)); cat f", "a=(`rm x`); cat f", "a=(<(rm x)); cat f",
            "cat \${a:-$(rm x)} f", "echo \"\${a:-`rm x`}\"; cat f", "echo $(( $(rm x) )); cat f", "(( a = $(rm x) )); cat f", "echo `rm x`; cat f",
        ).forEach { assertEquals(it, CommandAction.Run, commandLabel(it)?.action ?: CommandAction.Run) ; assertFalse(it, commandLabel(it)?.text == "Listed files") }
        assertRead("a=(one two); cat f", "Read f")
    }

    @Test fun setsidAndIoniceAreSeenThrough() {
        assertEquals(commandLabel("cat a.kt"), commandLabel("setsid -w cat a.kt"))
        assertEquals(commandLabel("cat a.kt"), commandLabel("ionice -c 3 -t cat a.kt"))
    }

    @Test fun labelsStayOneBoundedLine() {
        assertSearch("grep 'a\n  b' f", "Searched “a b” in f")
        val long = commandLabel("rg '${"word ".repeat(100)}'")!!.text
        assertTrue(long, long.length < 80 && long.endsWith("…”"))
        assertEquals(maxLabelLength, commandLabel("cat ${"a".repeat(500)}")!!.text.length)
    }

    @Test(timeout = 10_000) fun hugeInputIsCheap() {
        val fillers = listOf("(", "$(", "\"$(", "\${", "`", "<<A\n", "a;", "a|", "if ", "{ ", "'", "\"", "\\", "a=(", "((", "[[ ", "$((", "sed 1p;", "\n", "-", "sudo ", "cat a;", "grep 1p,1p, f;")
        for (filler in fillers) for (prefix in listOf("", "sed '", "rg '")) {
            val body = filler.repeat(32_000 / filler.length)
            repeat(3) { commandLabel(prefix + body); commandLabel("$prefix$body'") }
        }
        assertUnclear("cat " + "a".repeat(100_000))
        assertFalse(commandLabel("cat " + "a ".repeat(10_000))!!.text.contains('\n'))
    }
}
