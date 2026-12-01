package app.drydock.intellij.ui;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class PluginVersionTest {

    @Test
    void pluginIdMatchesItsDescriptorRegistration() throws Exception {
        assertEquals(PluginVersion.PLUGIN_ID, elementText(descriptor(), "id"),
                "PluginVersion's lookup id must match the plugin descriptor");
    }

    /**
     * The descriptor on the test classpath always carries a version: the
     * source plugin.xml declares a placeholder that patchPluginXml replaces
     * with the build's version. The lookup through PluginManagerCore itself
     * is covered by PluginVersionPlatformTest.
     */
    @Test
    void descriptorHasANonEmptyVersion() throws Exception {
        assertFalse(elementText(descriptor(), "version").isBlank(),
                "plugin.xml must declare a version (a placeholder at least) for patchPluginXml to stamp");
    }

    private static String elementText(Document descriptor, String tag) {
        var nodes = descriptor.getElementsByTagName(tag);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    private static Document descriptor() throws Exception {
        InputStream descriptor = PluginVersionTest.class.getResourceAsStream("/META-INF/plugin.xml");
        assertNotNull(descriptor, "plugin.xml must be on the test classpath");
        try (InputStream in = descriptor) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return factory.newDocumentBuilder().parse(in);
        }
    }
}
