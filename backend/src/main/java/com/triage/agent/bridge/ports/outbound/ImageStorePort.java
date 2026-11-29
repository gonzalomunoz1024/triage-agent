package com.triage.agent.bridge.ports.outbound;

import java.util.List;

import com.triage.agent.bridge.domain.ImageRef;
import com.triage.agent.bridge.domain.ImageUpload;
import com.triage.agent.bridge.domain.SavedImage;

import reactor.core.publisher.Mono;

/**
 * Keeps the pictures that come with a prompt somewhere an agent can be pointed to. The bridge
 * slice does not know where that is.
 */
public interface ImageStorePort {

    /** For an app without anywhere to keep pictures: a prompt that brings some is refused. */
    ImageStorePort NONE = new ImageStorePort() {
        @Override
        public Mono<List<SavedImage>> save(List<ImageUpload> images) {
            return images.isEmpty() ? Mono.just(List.of())
                    : Mono.error(new IllegalArgumentException("This app cannot take pictures with a prompt."));
        }

        @Override
        public ImageRef locate(SavedImage image) {
            return new ImageRef(image.path(), image.mimeType(), image.path());
        }
    };

    /**
     * Saves the pictures, in order.
     *
     * @return errors with IllegalArgumentException, in words for the person, when one of them is not a
     *         picture this app takes; nothing is saved then
     */
    Mono<List<SavedImage>> save(List<ImageUpload> images);

    /** Where a saved picture is on this machine. */
    ImageRef locate(SavedImage image);
}
