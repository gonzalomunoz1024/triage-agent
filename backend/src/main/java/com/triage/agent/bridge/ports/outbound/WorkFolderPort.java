package com.triage.agent.bridge.ports.outbound;

/** Where a shell command runs when the model does not name a folder. */
@FunctionalInterface
public interface WorkFolderPort {

    /**
     * @return the folder's full path, or null when there is none to offer, in which case the
     *         command runs wherever VS Code would run it
     */
    String workFolder();
}
