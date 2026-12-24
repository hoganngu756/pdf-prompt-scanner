package com.promptscanner.backend.cli;

import com.promptscanner.backend.dto.ScanResponse;

/** Where the results of a run go, one call per file named on the command line. */
interface Report {

    void scanned(String fileName, ScanResponse response);

    /** The file could not be scanned. The reason is already on stderr. */
    void failed(String fileName, String reason);

    /** Called once, after the last file. */
    void finish();
}
