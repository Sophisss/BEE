package org.unicam.intermediate.models.pojo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.Map;

@Setter
@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
public class Participant {
    private String id;
    private String name;
    private String position;
    private boolean processActive;
    private boolean positionFixed;
    private Map<String, Object> attributes = new HashMap<>();
}
