// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.viewmodel;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.Data;
import org.jspecify.annotations.NullMarked;
import org.springframework.validation.annotation.Validated;

@Data
@NullMarked
@Validated
public class SimulateBlockStateCall implements CallBundle {

    public static final int MAX_CALLS = 2;

    @JsonSetter(nulls = Nulls.SKIP)
    @NotNull
    @Valid
    // Its own instance, as the simulation completes it.
    private BlockOverride blockOverride = new BlockOverride();

    @JsonSetter(nulls = Nulls.AS_EMPTY)
    @Size(min = 1, max = MAX_CALLS)
    @Valid
    private List<@NotNull ContractCallRequest> calls = List.of();

    @JsonSetter(nulls = Nulls.AS_EMPTY)
    @Size(max = ContractCallRequest.STATE_OVERRIDES_MAX_SIZE)
    @Valid
    private List<@NotNull StateOverride> stateOverrides = List.of();
}
