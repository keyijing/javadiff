package javadiff;

import com.microsoft.z3.BitVecExpr;
import com.microsoft.z3.BitVecNum;
import com.microsoft.z3.BoolExpr;
import com.microsoft.z3.Model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Trace prefixes form a DAG. Resolve each join only after the input model is known. */
sealed interface Trace {
    record Step(Trace previous, String site, BitVecExpr iterations) implements Trace {
        Step(Trace previous, String site) { this(previous, site, null); }
    }

    record Choice(BoolExpr guard, Trace yes, Trace no) implements Trace {}

    default List<String> render(Model model) {
        var lines = new ArrayList<String>();
        Trace node = this;
        while (node != null) {
            if (node instanceof Choice c) {
                node = model.eval(c.guard, true).isTrue() ? c.yes : c.no;
            } else {
                Step step = (Step) node;
                String label = step.site;
                if (step.iterations != null) {
                    long n = ((BitVecNum) model.eval(step.iterations, true)).getBigInteger().longValue();
                    label += n == 0 ? " jump" : " fall-through x " + n + " -> jump";
                }
                lines.add(label);
                node = step.previous;
            }
        }
        Collections.reverse(lines);
        return lines;
    }
}
