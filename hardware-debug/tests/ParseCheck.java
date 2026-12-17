import javax.tools.*;
import com.sun.source.util.JavacTask;
import java.io.File;
import java.util.*;

/** 只做语法解析，不做符号解析（没有 android.jar 也能跑），用于交付前自检。 */
public class ParseCheck {
    public static void main(String[] args) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
        StandardJavaFileManager fm = compiler.getStandardFileManager(diags, null, null);
        List<File> files = new ArrayList<>();
        for (String a : args) files.add(new File(a));

        JavacTask task = (JavacTask) compiler.getTask(
                null, fm, diags, Arrays.asList("-proc:none"), null,
                fm.getJavaFileObjectsFromFiles(files));
        task.parse();

        int errors = 0;
        for (Diagnostic<? extends JavaFileObject> d : diags.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR) {
                errors++;
                System.out.println("ERROR " + d.getSource().getName() + ":"
                        + d.getLineNumber() + " " + d.getMessage(null));
            }
        }
        System.out.println(args.length + " 个文件，语法错误 " + errors + " 个");
        fm.close();
        System.exit(errors == 0 ? 0 : 1);
    }
}