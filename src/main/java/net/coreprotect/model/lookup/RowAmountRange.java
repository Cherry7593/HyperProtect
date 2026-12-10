package net.coreprotect.model.lookup;

/** Inclusive quantity of one recorded transaction, not a sum across rows. */
public record RowAmountRange(int min, int max) {
    public RowAmountRange {
        if (min < 1 || max < min) throw new IllegalArgumentException("Invalid row amount range");
    }

    public static RowAmountRange parse(String value) {
        if (!value.matches("[0-9]{1,10}(-[0-9]{1,10})?")) throw new IllegalArgumentException("Invalid row amount range");
        int dash = value.indexOf('-');
        int min = Integer.parseInt(dash < 0 ? value : value.substring(0, dash));
        return new RowAmountRange(min, dash < 0 ? min : Integer.parseInt(value.substring(dash + 1)));
    }
}
