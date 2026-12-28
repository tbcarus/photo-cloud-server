package ru.tbcarus.photocloudserver.integration;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "upload.max-concurrent-finalizations=1")
class UploadFinalizationSingleIntegrationTest extends UploadFinalizationIntegrationTest {}
