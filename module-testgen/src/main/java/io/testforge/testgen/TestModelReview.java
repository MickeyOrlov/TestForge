package io.testforge.testgen;

import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Review;
import io.testforge.testgen.TestModel.ReviewItem;
import io.testforge.testgen.TestModel.Step;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Whether each chain can become a finished test. Generated is not verified: a
 * chain stays {@code needs_review} until a person fills in what the document
 * cannot say — the statuses the system must answer and the objects to act on.
 */
public final class TestModelReview {

    private TestModelReview() {
    }

    public static Review assess(TestModel model) {
        List<ReviewItem> items = new ArrayList<>();
        for (Chain chain : model.chains()) {
            items.add(assess(model, chain));
        }
        return new Review(overall(items), items);
    }

    static ReviewItem assess(TestModel model, Chain chain) {
        List<String> blocked = new ArrayList<>();
        List<String> needs = new ArrayList<>(chain.needs());
        for (Step step : chain.allSteps()) {
            Optional<Operation> found = model.operation(step.operation());
            if (found.isEmpty()) {
                blocked.add(step.id() + ": operation " + step.operation() + " is not in the model");
                continue;
            }
            Operation operation = found.get();
            if (operation.requestBody() != null && !json(operation.requestBody().contentType())) {
                blocked.add(operation.call() + ": request body " + operation.requestBody().contentType()
                        + " is not emitted in format version " + TestModel.FORMAT_VERSION);
            }
            for (TestModel.Binding binding : step.bindings()) {
                if (binding.input() != null) {
                    model.input(binding.input()).filter(TestModel.Input::needsReview).ifPresent(input ->
                            needs.add("value of " + binding.in() + " parameter " + binding.name() + " for "
                                    + operation.call()));
                }
            }
            if (step.body() != null) {
                model.input(step.body()).filter(TestModel.Input::needsReview).ifPresent(input ->
                        needs.add("request body of " + operation.call()));
            }
            TestModel.Check check = model.check(step.id()).orElse(null);
            if (check == null || !check.reviewed()) {
                needs.add("expected status of " + operation.call() + (check == null || check.documentedStatuses()
                        .isEmpty() ? "" : " (documented: " + String.join(", ", check.documentedStatuses()) + ")"));
            }
            needs.addAll(step.needs());
        }
        if (!blocked.isEmpty()) {
            return new ReviewItem(chain.id(), Review.BLOCKED, blocked);
        }
        return new ReviewItem(chain.id(), needs.isEmpty() ? Review.READY : Review.NEEDS_REVIEW, needs);
    }

    static boolean json(String contentType) {
        if (contentType == null) {
            return true;
        }
        String type = contentType.toLowerCase(Locale.ROOT);
        return type.equals("application/json") || type.endsWith("+json") || type.startsWith("application/json;");
    }

    private static String overall(List<ReviewItem> items) {
        if (items.stream().allMatch(item -> item.status().equals(Review.READY))) {
            return Review.READY;
        }
        if (items.stream().allMatch(item -> item.status().equals(Review.BLOCKED))) {
            return Review.BLOCKED;
        }
        return Review.NEEDS_REVIEW;
    }
}
