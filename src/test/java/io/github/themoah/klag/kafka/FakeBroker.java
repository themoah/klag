package io.github.themoah.klag.kafka;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.message.ApiVersionsResponseData;
import org.apache.kafka.common.message.ApiVersionsResponseData.ApiVersion;
import org.apache.kafka.common.message.ListOffsetsRequestData;
import org.apache.kafka.common.message.ListOffsetsResponseData;
import org.apache.kafka.common.message.ListOffsetsResponseData.ListOffsetsPartitionResponse;
import org.apache.kafka.common.message.ListOffsetsResponseData.ListOffsetsTopicResponse;
import org.apache.kafka.common.message.MetadataResponseData;
import org.apache.kafka.common.message.MetadataResponseData.MetadataResponseBroker;
import org.apache.kafka.common.message.MetadataResponseData.MetadataResponsePartition;
import org.apache.kafka.common.message.MetadataResponseData.MetadataResponseTopic;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.protocol.ApiMessage;
import org.apache.kafka.common.protocol.ByteBufferAccessor;
import org.apache.kafka.common.protocol.Errors;
import org.apache.kafka.common.requests.RequestHeader;
import org.apache.kafka.common.requests.RequestUtils;

/**
 * Single-node broker speaking just enough of the Kafka protocol for a real AdminClient to
 * describe one two-partition topic and list its offsets. Lets tests cover what the client
 * libraries do with broker states (no leader, no controller) that a fake service would hide.
 */
class FakeBroker implements AutoCloseable {

  static final String TOPIC = "orders";
  static final int PARTITIONS = 2;
  static final String CLUSTER_ID = "fake-cluster";

  private static final int NODE_ID = 1;

  volatile Set<Integer> leaderless = Set.of();
  volatile boolean hasController = true;

  private final Uuid topicId = Uuid.randomUuid();
  private final ServerSocket server;

  FakeBroker() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    daemon(() -> {
      while (true) {
        Socket socket = server.accept();
        daemon(() -> serve(socket));
      }
    });
  }

  String bootstrapServers() {
    return server.getInetAddress().getHostAddress() + ":" + server.getLocalPort();
  }

  @Override
  public void close() throws IOException {
    server.close();
  }

  private interface IoTask {
    void run() throws IOException;
  }

  private static void daemon(IoTask task) {
    Thread thread = new Thread(() -> {
      try {
        task.run();
      } catch (IOException closed) {
        // Socket closed by the test or the client.
      }
    }, "fake-broker");
    thread.setDaemon(true);
    thread.start();
  }

  private void serve(Socket socket) throws IOException {
    try (socket) {
      DataInputStream in = new DataInputStream(socket.getInputStream());
      DataOutputStream out = new DataOutputStream(socket.getOutputStream());
      while (true) {
        ByteBuffer request = ByteBuffer.wrap(in.readNBytes(in.readInt()));
        RequestHeader header = RequestHeader.parse(request);
        short version = header.apiVersion();
        ApiMessage body = switch (header.apiKey()) {
          case API_VERSIONS -> apiVersions();
          case METADATA -> metadata();
          case LIST_OFFSETS ->
            listOffsets(new ListOffsetsRequestData(new ByteBufferAccessor(request), version));
          default -> throw new IOException("unexpected request " + header.apiKey());
        };
        var responseHeader = header.toResponseHeader();
        ByteBuffer response = RequestUtils.serialize(
          responseHeader.data(), responseHeader.headerVersion(), body, version);
        out.writeInt(response.remaining());
        out.write(response.array(), response.arrayOffset() + response.position(), response.remaining());
        out.flush();
      }
    }
  }

  private static ApiMessage apiVersions() {
    ApiVersionsResponseData data = new ApiVersionsResponseData();
    for (ApiKeys key : List.of(ApiKeys.API_VERSIONS, ApiKeys.METADATA, ApiKeys.LIST_OFFSETS)) {
      data.apiKeys().add(new ApiVersion().setApiKey(key.id)
        .setMinVersion(key.oldestVersion()).setMaxVersion(key.latestVersion()));
    }
    return data;
  }

  private ApiMessage metadata() {
    MetadataResponseTopic topic = new MetadataResponseTopic().setName(TOPIC).setTopicId(topicId);
    for (int p = 0; p < PARTITIONS; p++) {
      boolean offline = leaderless.contains(p);
      topic.partitions().add(new MetadataResponsePartition()
        .setPartitionIndex(p)
        .setErrorCode(offline ? Errors.LEADER_NOT_AVAILABLE.code() : Errors.NONE.code())
        .setLeaderId(offline ? -1 : NODE_ID)
        .setReplicaNodes(List.of(NODE_ID))
        .setIsrNodes(List.of(NODE_ID)));
    }
    MetadataResponseData data = new MetadataResponseData()
      .setClusterId(CLUSTER_ID)
      .setControllerId(hasController ? NODE_ID : -1);
    data.brokers().add(new MetadataResponseBroker().setNodeId(NODE_ID)
      .setHost(server.getInetAddress().getHostAddress()).setPort(server.getLocalPort()));
    data.topics().add(topic);
    return data;
  }

  private static ApiMessage listOffsets(ListOffsetsRequestData request) {
    ListOffsetsResponseData data = new ListOffsetsResponseData();
    request.topics().forEach(topic -> {
      ListOffsetsTopicResponse response = new ListOffsetsTopicResponse().setName(topic.name());
      topic.partitions().forEach(p -> response.partitions().add(new ListOffsetsPartitionResponse()
        .setPartitionIndex(p.partitionIndex())
        .setOffset(p.timestamp() == 0 ? 0 : 1000)
        .setTimestamp(1000)));
      data.topics().add(response);
    });
    return data;
  }
}
