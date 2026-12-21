package local.bankscriptrepair.incident;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** Parse verified source for line boundaries without compilation or annotation processing. */
final class JavaSourceUnits {
    record Unit(int first, int last, String name, boolean method) {
        boolean covers(int start, int end) {
            return first <= start && last >= end;
        }
    }

    static List<Unit> parse(String text) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IOException("JDK required for source preparation");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var file = new SimpleJavaFileObject(URI.create("string:///Pinned.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignored) { return text; }
        };
        try (var files = compiler.getStandardFileManager(diagnostics, null, null)) {
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null, List.of(file));
            CompilationUnitTree tree = task.parse().iterator().next();
            if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == javax.tools.Diagnostic.Kind.ERROR))
                throw new IOException("Pinned Java source did not parse");
            var positions = Trees.instance(task).getSourcePositions();
            var units = new ArrayList<Unit>();
            new TreeScanner<Void, Void>() {
                private void store(Tree node, String name, boolean method) {
                    long start = positions.getStartPosition(tree, node), end = positions.getEndPosition(tree, node);
                    if (start >= 0 && end > start)
                        units.add(new Unit((int) tree.getLineMap().getLineNumber(start),
                                (int) tree.getLineMap().getLineNumber(end - 1), name, method));
                }

                @Override public Void visitMethod(MethodTree node, Void ignored) {
                    if (node.getBody() != null) store(node, node.getName().toString(), true);
                    return null;
                }

                @Override public Void visitVariable(VariableTree node, Void ignored) {
                    store(node, node.getName().toString(), false);
                    return null;
                }
            }.scan(tree, null);
            return List.copyOf(units);
        }
    }
}
