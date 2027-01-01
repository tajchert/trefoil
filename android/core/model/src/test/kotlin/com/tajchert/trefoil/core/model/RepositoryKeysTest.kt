package com.tajchert.trefoil.core.model

import com.tajchert.trefoil.core.model.RepositoryKeys as K
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryKeysTest {
    @Test fun githubSpellingsShareOneKey() {
        listOf(
            "https://github.com/octo/demo",
            "https://github.com/octo/demo.git",
            "https://github.com/Octo/Demo.git/",
            "HTTPS://GITHUB.COM/octo/demo",
            "http://github.com/octo/demo",
            "https://user:secret@github.com/octo/demo.git",
            "https://github.com:443/octo/demo.git",
            "ssh://git@github.com/octo/demo.git",
            "ssh://git@github.com:22/octo/demo",
            "git://github.com/octo/demo.git",
            "git@github.com:octo/demo.git",
            "git@github.com:/octo/demo",
            "github.com:octo/demo.git",
            "  git@github.com:Octo/Demo.GIT  ",
        ).forEach { assertEquals(it, "github.com/octo/demo", K.fromRemote(it)) }
    }

    @Test fun gitlabKeepsSubgroups() {
        listOf(
            "https://gitlab.com/group/sub/project.git",
            "git@gitlab.com:group/sub/project.git",
            "ssh://git@gitlab.com/Group/Sub/Project",
            "ssh://git@altssh.gitlab.com:443/group/sub/project.git",
        ).forEach { assertEquals(it, "gitlab.com/group/sub/project", K.fromRemote(it)) }
        assertEquals("gitlab.example.org/a/b/c/d", K.fromRemote("git@gitlab.example.org:a/b/c/d.git"))
    }

    @Test fun genericAndOtherHosts() {
        assertEquals("git.example.com/team/repo", K.fromRemote("https://git.example.com/team/repo.git"))
        assertEquals("git.example.com/team/repo", K.fromRemote("deploy@git.example.com:team/repo"))
        assertEquals("bitbucket.org/team/repo", K.fromRemote("git@altssh.bitbucket.org:team/repo.git"))
        assertEquals("bitbucket.org/team/repo", K.fromRemote("https://bitbucket.org/team/repo.git"))
        assertEquals("dev.azure.com/org/proj/_git/repo", K.fromRemote("git@ssh.dev.azure.com:v3/org/proj/repo"))
        // Azure keeps a `.git` that is part of the name.
        assertEquals("dev.azure.com/org/proj/_git/repo.git", K.fromRemote("https://dev.azure.com/org/proj/_git/repo.git"))
        assertEquals("[::1]/a/b", K.fromRemote("ssh://[::1]/a/b"))
        assertEquals("[::1]/a/b", K.fromRemote("[::1]:a/b"))
    }

    @Test fun anyDevAzureComSubdomainIsAzure() {
        assertEquals("org.dev.azure.com/proj/_git/repo.git", K.fromRemote("https://org.dev.azure.com/proj/_git/repo.git"))
        assertEquals("notdev.azure.com/a/b", K.fromRemote("https://notdev.azure.com/a/b.git"))
    }

    @Test fun userinfoEndsAtTheLastAt() {
        assertEquals("github.com/octo/demo", K.fromRemote("https://user:p@ss@github.com/octo/demo.git"))
        assertEquals("github.com/octo/demo", K.fromRemote("ssh://me@corp.example@github.com/octo/demo"))
    }

    @Test fun ipv6HostsAreSpelledOneWay() {
        assertEquals("[::1]/a/b", K.fromRemote("[0:0:0:0:0:0:0:1]:a/b"))
        assertEquals("[2001:db8::1]/a/b", K.fromRemote("git@[2001:0DB8:0:0:0:0:0:0001]:a/b"))
        assertEquals("[2001:db8::1]/a/b", K.fromRemote("ssh://git@[2001:db8:0::1]:22/a/b"))
        assertEquals("The first of equal zero runs is compressed", "[1::2:0:0:3:4]/a/b", K.fromRemote("[1:0:0:2:0:0:3:4]:a/b"))
        assertEquals("A single zero group stays", "[1:0:2:3:4:5:6:7]/a/b", K.fromRemote("[1:0:2:3:4:5:6:7]:a/b"))
        assertEquals("[::ffff:c0a8:1]/a/b", K.fromRemote("[::ffff:192.168.0.1]:a/b"))
        listOf("[1:2]:a/b", "[1::2::3]:a/b", "[12345::]:a/b", "[:1::]:a/b", "[::1.2.3.256]:a/b", "ssh://[1:2]/a/b")
            .forEach { assertNull(it, K.parse(it)) }
    }

    @Test fun escapedNamesCompareEqual() {
        assertEquals(K.fromRemote("https://example.com/a/b%20(c)"), K.fromRemote("https://example.com/a/b%20%28c%29"))
        assertEquals("example.com/a/b%20(c)", K.fromRemote("https://example.com/a/B (c)"))
        assertEquals("example.com/a/%c3%a4", K.fromRemote("https://example.com/a/%C3%84"))
    }

    @Test fun remotesWithoutHostKeepThemselves() {
        assertNull(K.parse("/srv/git/repo.git"))
        assertNull(K.parse("C:/repos/demo"))
        assertNull(K.parse("https://github.com/octo"))
        assertEquals("/srv/git/repo", K.fromRemote("/srv/git/repo.git"))
        assertEquals("file:///srv/git/repo", K.fromRemote("file:///srv/git/repo.git"))
        // An unparsed URL keeps no password.
        assertEquals("ftp://host/x", K.normalize("ftp://user:pw@host/x"))
    }

    @Test fun gitSuffixComesOffOnce() {
        assertEquals("https://git.example.com/repo.git", K.normalize("https://git.example.com/repo.git.git"))
        assertEquals("git+ssh://git.example.com/srv/app", K.normalize("git+ssh://git@git.example.com/srv/app/.git"))
    }

    @Test fun hashAndPercentAreLiteralInGitPaths() {
        val key = "code.example.test/team/spec%232026"
        listOf("ssh://git@code.example.test/team/spec#2026.git", "git@code.example.test:/team/spec#2026.git", "git://code.example.test/team/spec#2026.git")
            .forEach { assertEquals(it, key, K.normalize(it)) }
        assertEquals("code.example.test/team/spec%25232026", K.normalize("git@code.example.test:/team/spec%232026.git"))
    }

    @Test fun sameRepositoryComparesStoredKey() {
        assertTrue(K.sameRepository("github.com/octo/demo", "git@github.com:Octo/demo.git"))
        assertTrue(K.sameRepository("GitHub.com/Octo/Demo", "https://github.com/octo/demo"))
        assertFalse(K.sameRepository("github.com/octo/demo", "https://github.com/octo/demo-2"))
        assertFalse(K.sameRepository("github.com/octo/demo", "https://gitlab.com/octo/demo"))
        assertFalse(K.sameRepository(null, "https://github.com/octo/demo"))
        assertFalse(K.sameRepository("", "https://github.com/octo/demo"))
        assertFalse(K.sameRepository("github.com/octo/demo", " "))
    }

    @Test fun encodedSlashesSeparateSshAndGitPaths() {
        listOf("ssh://git@example.com/team%2Fdemo.git", "git://example.com/team%2f%2F/demo.git")
            .forEach { assertEquals(it, "example.com/team/demo", K.normalize(it)) }
        // Git sends SCP paths literally.
        assertEquals("example.com/team/sub%252fdemo", K.normalize("git@example.com:team/sub%2Fdemo.git"))
    }
}
