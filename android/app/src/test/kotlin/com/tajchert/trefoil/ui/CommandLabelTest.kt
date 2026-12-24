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
        assertRan("zsh -lc 'ls -la'", "Ran ls")
        assertRan("echo hi", "Ran echo")
        assertRan("mkdir -p out && make", "Ran make")
        assertRan("cat a.txt | grep foo", "Ran cat and grep")
        assertRan("ls | grep foo", "Ran ls and grep")
    }

    @Test fun commandsThatMayWriteAreNeverReadsOrSearches() {
        listOf(
            "cat a > b", "cat a >> b", "cat a >| b", "cat a &> b", "cat a >& b", "cat a > \"\$OUT\"", "cat a | sh", "cat a | tee b", "cat a | sudo tee b",
            "sed -i s/a/b/ f", "sed -i '' 1d f", "sed -n -i 1p f", "sed --in-place 1d f", "sed 'w out' f", "sed -n '1w out' f", "sed \"\$S\" f", "sed 1e f",
            "find . -delete", "find . -name '*.o' -delete", "find . -name x -exec rm {} +", "find . -name x -fprint out", "find . -name x | xargs rm",
            "cat list | xargs cat", "grep -l x src/* | xargs sed -i s/x/y/", "rg --pre ./tool foo", "rg --files", "rg foo > out.txt", "grep foo a.txt | sort -o a.txt",
            "cat a | sort -uo b", "cat a | uniq - b", "cat <(make)", "cat a > >(sh)", "cat \$(make list)", "grep `make` a", "cat a; rm b", "cat a & rm b", "cat a && mkdir b",
            "if cat a; then rm a; fi", "cat a || cat b", "source env.sh; cat a", "eval x; cat a", "nohup cat a", "cat /dev/urandom", "cat 1<>f",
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
        assertRan("cat > f <<'EOF'\nrm -rf x; don't \$(\nEOF\nls", "Ran cat and ls")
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
