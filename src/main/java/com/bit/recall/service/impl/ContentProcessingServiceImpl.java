package com.bit.recall.service.impl;

import com.bit.recall.ai.AiModel;
import com.bit.recall.ai.AiModelFactory;
import com.bit.recall.domain.UserAiPreference;
import com.bit.recall.service.RecallItemGenerator;
import com.bit.recall.config.ContentProcessorConfig;
import com.bit.recall.domain.Content;
import com.bit.recall.domain.RevisionDepth;
import com.bit.recall.domain.Status;
import com.bit.recall.domain.model.RecallCardDto;
import com.bit.recall.domain.model.ContentCreatedEvent;
import com.bit.recall.exception.BitRecallErrorCode;
import com.bit.recall.exception.BitRecallException;
import com.bit.recall.repo.ContentRepository;
import com.bit.recall.service.ContentProcessingService;
import com.bit.recall.service.AiConfigureService;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.micronaut.runtime.event.annotation.EventListener;
import io.micronaut.scheduling.annotation.Async;
import jakarta.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.time.Duration;
import java.time.Instant;

import static com.bit.recall.promptsUtil.Prompts.CONTENT_PROCESSOR_PROMPT;

@Singleton
@Slf4j
@RequiredArgsConstructor
public class ContentProcessingServiceImpl implements ContentProcessingService{

    private final AiModelFactory aiModelFactory;
    private final RecallItemGenerator recallItemGenerator;
    private final ContentRepository contentRepository;
    private final EncryptionService encryptionService;
    private final AiConfigureService aiConfigureService;
    private final RecallCardsService recallCardsService;
    private final ContentProcessorConfig config;

    @Override
    @EventListener
    @Async
    public void processContent(ContentCreatedEvent event) {
        log.info("Processing content with ID: {}", event.contentId());

        UUID contentUuid = UUID.fromString(event.contentId());
        UUID attemptId = UUID.randomUUID();
        Instant staleBefore = Instant.now().minusSeconds(config.staleAfter());
        if (contentRepository.claimForProcessing(contentUuid, attemptId, config.maxRetries(), staleBefore) != 1) {
            log.info("Skipping content {} because it is already processed, claimed, or out of retries", event.contentId());
            return;
        }
        try {
            var content = fetchContent(event.contentId());

            UUID userId = UUID.fromString(event.userId());
            UserAiPreference preference = Optional.ofNullable(aiConfigureService.getPreferenceForUser(userId))
                    .orElseThrow(() -> new BitRecallException(BitRecallErrorCode.NOT_FOUND, "AI preference not found for user ID: " + userId));
            AiModel aiModel = aiModelFactory.getModel(preference.getPreferredProvider());
            String decryptedApiKey = encryptionService.decrypt(preference.getEncryptedApiKey());

            List<RecallCardDto> recallCardDtos = processText(aiModel,
                                                             decryptedApiKey,
                                                             content.getText(),
                                                             content.getRevisionDepth());
            recallCardsService.persist(recallCardDtos, UUID.fromString(event.topicId()), contentUuid, attemptId);
        } catch (RuntimeException | JsonProcessingException e) {
            log.error("Content processing failed for content ID: {}", event.contentId(), e);
            persistFailureStatus(contentUuid, attemptId, e);
            throw new BitRecallException(BitRecallErrorCode.AI_SERVICE_ERROR,
                    "Error while processing content ID: " + event.contentId(), e);
        }
    }

    private void persistFailureStatus(UUID contentId, UUID attemptId, Exception processingError) {
        try {
            int attempt = contentRepository.findById(contentId)
                    .map(content -> content.getProcessingAttemptCount() == null ? 1 : content.getProcessingAttemptCount())
                    .orElse(1);
            long delaySeconds = Math.min(30L * (1L << Math.min(Math.max(attempt - 1, 0), 10)), 21_600L);
            Instant nextAttemptAt = Instant.now().plusSeconds(delaySeconds);
            int updated = contentRepository.markAttemptFailed(contentId, attemptId, nextAttemptAt);
            if (updated == 1) {
                log.warn("Marked contentId={} failed for attemptId={}; attempt={}, retryAfterSeconds={}, nextAttemptAt={}",
                        contentId, attemptId, attempt, delaySeconds, nextAttemptAt);
            } else {
                log.warn("Could not mark contentId={} failed for attemptId={}; processing claim is no longer owned",
                        contentId, attemptId);
            }
        } catch (RuntimeException persistenceError) {
            log.error("Failed to persist PROCESSING_FAILED for content ID {}; original processing error follows",
                    contentId, persistenceError);
            processingError.addSuppressed(persistenceError);
        }
    }

    private List<RecallCardDto> processText(AiModel aiModel, String apiKey, String text, RevisionDepth revisionDepth) {
        String userPrompt = """
            Revision Depth: %s

            SOURCE MATERIAL:
            %s
            """.formatted(revisionDepth.name(), text);

        return recallItemGenerator.generateRecallItems(aiModel.getChatModel(apiKey), CONTENT_PROCESSOR_PROMPT, userPrompt);
    }

    private Content fetchContent(String contentId) {
        return contentRepository.findById(UUID.fromString(contentId))
                .orElseThrow(() -> new BitRecallException(BitRecallErrorCode.NOT_FOUND, "Topic not found with id: " + contentId));

    }
}
