package dev.graphharness.kernel;

/** Confirms that the gateway has registered the identical per-run and pair limits. */
@FunctionalInterface
public interface ComparisonBudgetAccess {
    ComparisonBudgetAccess UNAVAILABLE = requirement -> false;

    boolean registered(ComparisonModels.BudgetRequirement requirement);
}
