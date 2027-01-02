package com.tajchert.trefoil.ui.addproject

import com.tajchert.trefoil.core.model.AddProjectConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NewProjectPreviewTest {
    private val older = AddProjectConfig("/data/projects", "", false, emptyMap(), windowsHost = false, cloneSupported = false)

    @Test fun previewUsesTheProjectsFolderTheServerReports() {
        assertEquals("/home/me/code/my-app", newProjectPreview(older.copy(newProjectDestination = "/home/me/code"), " My app "))
        assertEquals("Older servers", "/data/projects/my-app", newProjectPreview(older, "My app"))
        assertNull(newProjectPreview(older, " ")); assertNull(newProjectPreview(null, "My app"))
    }
}
