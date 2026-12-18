package com.warkop.launcher;

/** Small testable state machine for wizard navigation. */
final class FirstRunWizardNavigation {
    enum Page { WELCOME, MARIADB, ACCOUNTS, CONFIRM, RUNNING, COMPLETE }
    private Page page = Page.WELCOME;

    Page page() { return page; }

    boolean next() {
        Page before = page;
        page = switch (page) {
            case WELCOME -> Page.MARIADB;
            case MARIADB -> Page.ACCOUNTS;
            case ACCOUNTS -> Page.CONFIRM;
            default -> page;
        };
        return page != before;
    }

    boolean back() {
        Page before = page;
        page = switch (page) {
            case MARIADB -> Page.WELCOME;
            case ACCOUNTS -> Page.MARIADB;
            case CONFIRM -> Page.ACCOUNTS;
            default -> page;
        };
        return page != before;
    }

    boolean beginSetup() {
        if (page != Page.CONFIRM) return false;
        page = Page.RUNNING;
        return true;
    }

    void setupFailed() {
        if (page == Page.RUNNING) page = Page.CONFIRM;
    }

    boolean setupSucceeded() {
        if (page != Page.RUNNING) return false;
        page = Page.COMPLETE;
        return true;
    }
}
