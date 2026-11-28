package com.triage.agent.devin.ports.outbound;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.triage.agent.devin.domain.DevinTriage;

/** Where triages and their evidence files live on this Mac. */
public interface TriageStorePort {

    void save(DevinTriage triage);

    List<DevinTriage> loadAll();

    /** The folder for one triage's files; created when missing. */
    Path folder(String triageId);

    /** Generated playbooks already stored in Devin, by {@code PlaybookTemplate.key}. */
    Map<String, String> playbookIds();

    void rememberPlaybook(String key, String playbookId);

    void forgetPlaybook(String key);
}
