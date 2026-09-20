package in.simplifymoney.ledgersync.dynamo;

import in.simplifymoney.ledgersync.store.DocumentStore;
import in.simplifymoney.ledgersync.store.DocumentStoreProvider;

public class DynamoDocumentStoreProvider implements DocumentStoreProvider {
    @Override
    public DocumentStore create(String endpoint) {
        return new DynamoDocumentStore(endpoint);
    }
}
