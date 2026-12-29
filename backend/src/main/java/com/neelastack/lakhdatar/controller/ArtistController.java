package com.neelastack.lakhdatar.controller;

import com.neelastack.lakhdatar.security.UserPrincipal;
import com.neelastack.lakhdatar.service.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ArtistController {
    private final ArtistService artists;
    private final ArtistFollowService follows;
    private final ClientAddressService clients;
    public record Join(@NotBlank @Email @Size(max=254) String email) {}
    public record Action(@NotNull UUID token, @NotNull Boolean confirm) {}

    @GetMapping("/public/artists/{id}")
    public ArtistService.Profile profile(@PathVariable UUID id) { return artists.profile(id); }

    @PostMapping("/public/artists/{id}/follow") @ResponseStatus(HttpStatus.ACCEPTED)
    public void follow(@PathVariable UUID id,@Valid @RequestBody Join body,HttpServletRequest request) {
        follows.join(id,body.email(),clients.resolve(request));
    }

    @PostMapping("/public/artist-follow") @ResponseStatus(HttpStatus.NO_CONTENT)
    public void manage(@Valid @RequestBody Action action) { follows.manage(action.token(),action.confirm()); }

    @GetMapping("/admin/events/{event}/artists")
    public List<ArtistService.Option> options(@PathVariable UUID event,Authentication auth) {
        return artists.options(event,(UserPrincipal)auth.getPrincipal());
    }

    @PostMapping("/admin/events/{event}/artists")
    public UUID create(@PathVariable UUID event,@Valid @RequestBody ArtistService.Details body,Authentication auth) {
        return artists.save(event,null,body,(UserPrincipal)auth.getPrincipal());
    }

    @PutMapping("/admin/events/{event}/artists/{artist}")
    public UUID update(@PathVariable UUID event,@PathVariable UUID artist,
                       @Valid @RequestBody ArtistService.Details body,Authentication auth) {
        return artists.save(event,artist,body,(UserPrincipal)auth.getPrincipal());
    }

    @PutMapping("/admin/events/{event}/lineup/{artist}")
    public void attach(@PathVariable UUID event,@PathVariable UUID artist,Authentication auth) {
        artists.change(event,artist,true,(UserPrincipal)auth.getPrincipal());
    }

    @DeleteMapping("/admin/events/{event}/lineup/{artist}")
    public void remove(@PathVariable UUID event,@PathVariable UUID artist,Authentication auth) {
        artists.change(event,artist,false,(UserPrincipal)auth.getPrincipal());
    }
}
