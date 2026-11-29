package com.triage.agent.workspace.adapters.inbound;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.triage.agent.bridge.domain.ImageRef;
import com.triage.agent.bridge.domain.ImageUpload;
import com.triage.agent.bridge.domain.SavedImage;
import com.triage.agent.bridge.ports.outbound.ImageStorePort;
import com.triage.agent.workspace.application.WorkspaceUploads;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Keeps the pictures of a prompt in the workspace folder, where the agents work anyway. */
@Component
@RequiredArgsConstructor
public class UploadsAdapter implements ImageStorePort {

    private final WorkspaceUploads uploads;

    @Override
    public Mono<List<SavedImage>> save(List<ImageUpload> images) {
        if (images.isEmpty()) {
            return Mono.just(List.of());
        }
        return Mono.fromCallable(() -> {
            List<WorkspaceUploads.Kept> kept = uploads.save(images.stream()
                    .map(image -> new WorkspaceUploads.Incoming(image.name(), image.dataUrl())).toList());
            List<SavedImage> saved = new ArrayList<>();
            for (int i = 0; i < kept.size(); i++) {
                WorkspaceUploads.Kept picture = kept.get(i);
                String given = images.get(i).name();
                saved.add(new SavedImage(given == null || given.isBlank() ? picture.file() : given.strip(),
                        picture.path(), picture.mimeType(), picture.bytes()));
            }
            return List.copyOf(saved);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public ImageRef locate(SavedImage image) {
        return new ImageRef(uploads.locate(image.path()).toString(), image.mimeType(), image.path());
    }
}
