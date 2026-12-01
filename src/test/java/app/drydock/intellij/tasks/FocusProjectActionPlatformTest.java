package app.drydock.intellij.tasks;

import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.content.ContentManager;

import java.lang.reflect.Proxy;

/** The tool window content the real factory builds, as {@code Drydock.FocusProject} looks it up. */
public class FocusProjectActionPlatformTest extends BasePlatformTestCase {

    public void testPanelIsTheContentRootTheActionResolves() {
        ContentManager contents = ContentFactory.getInstance().createContentManager(false, getProject());
        Disposer.register(getTestRootDisposable(), contents);
        ToolWindow window = (ToolWindow) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {ToolWindow.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getContentManager" -> contents;
                    default -> method.getReturnType() == boolean.class ? Boolean.FALSE : null;
                });
        new DrydockToolWindowFactory().createToolWindowContent(getProject(), window);

        assertEquals(1, contents.getContentCount());
        assertTrue("the panel stays the content root, with the footer mounted inside it",
                contents.getContent(0).getComponent() instanceof TaskTreePanel);
        assertSame(contents.getContent(0).getComponent(), FocusProjectAction.panel(contents));
    }
}
