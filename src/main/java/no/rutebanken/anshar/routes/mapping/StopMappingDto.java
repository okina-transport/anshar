package no.rutebanken.anshar.routes.mapping;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class StopMappingDto {
    private String netexId;
    private String originalId;
    private String name;
}
