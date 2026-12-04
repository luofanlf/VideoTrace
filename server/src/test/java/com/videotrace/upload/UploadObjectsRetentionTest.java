package com.videotrace.upload;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class UploadObjectsRetentionTest {
    @Test void removesVersionsOfOnlyTheExpiredKeyEvenWhenItsReplacementSharesThePrefix() throws Exception {
        var client = mock(MinioClient.class);
        String old = "videos/abc";
        String replacement = UploadObjects.sourceKey("abc", old);
        var objects = List.of(item(old, "v2"), item(old, "v1"), item(replacement, "new"));
        when(client.listObjects(any())).thenReturn(objects);
        new UploadObjects(client, "test").removeSource(old);
        var listing = ArgumentCaptor.forClass(ListObjectsArgs.class);
        verify(client).listObjects(listing.capture());
        assertTrue(listing.getValue().includeVersions());
        var deletions = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client, times(2)).removeObject(deletions.capture());
        assertTrue(deletions.getAllValues().stream().allMatch(a -> old.equals(a.object())));
        assertEquals(List.of("v2", "v1"), deletions.getAllValues().stream().map(RemoveObjectArgs::versionId).toList());
    }

    private Result<Item> item(String key, String version) {
        Item item = mock(Item.class);
        when(item.objectName()).thenReturn(key);
        when(item.versionId()).thenReturn(version);
        return new Result<>(item);
    }
}
