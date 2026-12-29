package org.bsrserver.altair.velocity.data;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

@Data
public class ServerGroup implements Serializable {
    // Retain the UID for existing v2 snapshots.
    private static final long serialVersionUID = -6784775387758877370L;

    private Integer groupId;
    private String name;
    private List<Integer> parents;
    private List<Integer> servers;
    private List<Integer> accounts;
}
