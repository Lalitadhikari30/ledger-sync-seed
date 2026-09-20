package in.simplifymoney.ledgersync.store;

/**
 * Service provider interface for instantiating DocumentStore implementations.
 * Enables decoupling AWS SDK dependencies into the dynamo sourceSet via ServiceLoader.
 */
public interface DocumentStoreProvider {
    DocumentStore create(String endpoint);
}
