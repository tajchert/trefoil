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

    @Test fun sameRepositoryComparesStoredKey() {
        assertTrue(K.sameRepository("github.com/octo/demo", "git@github.com:Octo/demo.git"))
        assertTrue(K.sameRepository("GitHub.com/Octo/Demo", "https://github.com/octo/demo"))
        assertFalse(K.sameRepository("github.com/octo/demo", "https://github.com/octo/demo-2"))
        assertFalse(K.sameRepository("github.com/octo/demo", "https://gitlab.com/octo/demo"))
        assertFalse(K.sameRepository(null, "https://github.com/octo/demo"))
        assertFalse(K.sameRepository("", "https://github.com/octo/demo"))
        assertFalse(K.sameRepository("github.com/octo/demo", " "))
    }
}
