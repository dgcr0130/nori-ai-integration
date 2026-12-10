package example;

import static org.assertj.core.api.Assertions.assertThat;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.config.AiContractCatalog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** retention 프로필의 세 도구 등록이 3.10 공유 픽스처와 같은 계약 바이트를 만드는지 확인한다. */
class HeaderContractFixtureTest {
    @Test void headerContractMatchesGoldenBytes() throws IOException {
        byte[] golden;
        try (var input = HeaderContractFixtureTest.class.getResourceAsStream("/protocol-v2/contract-header.json")) {
            if (input == null) throw new AssertionError("공유 픽스처가 없습니다: contract-header.json");
            golden = input.readAllBytes();
        }
        assertThat(AiAccessDecisionProvider.digestOf(golden))
                .isEqualTo("c4b1f501f57f5ffc9cec9be14a7996e5e369645fccdae32d69e8834046563a8e");
        // 연결하지 않는 DataSource로 등록 Bean만 만든다. 계약 직렬화는 DB를 쓰지 않는다.
        var retention = new HeaderRetention();
        var store = new HeaderRetention.RetentionStore(new DriverManagerDataSource());
        var catalog = new AiContractCatalog("HeaderExample", "DEMO_REVIEW", List.of(new HeaderExampleApplication().exampleRead(),
                retention.exampleCommunication(store), retention.exampleDeadLetter(store)), List.of());
        assertThat(new String(catalog.json(), StandardCharsets.UTF_8)).isEqualTo(new String(golden, StandardCharsets.UTF_8));
    }
}
