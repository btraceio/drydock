package app.drydock.intellij.ui;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import org.w3c.dom.Document;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;

/** {@link PluginVersion#current()} against the running IDE's plugin registry. */
public class PluginVersionPlatformTest extends BasePlatformTestCase {

    public void testCurrentIsTheNonBlankVersionOfTheLoadedDescriptor() throws Exception {
        String current = PluginVersion.current();
        assertFalse("the plugin lookup must resolve the loaded Drydock plugin", current.isBlank());

        InputStream descriptor = PluginVersion.class.getResourceAsStream("/META-INF/plugin.xml");
        assertNotNull("plugin.xml must be on the test classpath", descriptor);
        try (InputStream in = descriptor) {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            Document document = factory.newDocumentBuilder().parse(in);
            String declared = document.getElementsByTagName("version").item(0).getTextContent().trim();
            assertFalse("the descriptor must declare a version", declared.isBlank());
            assertEquals(declared, current);
        }
    }
}
