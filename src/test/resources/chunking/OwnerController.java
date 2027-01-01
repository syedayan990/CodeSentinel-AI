package org.example.owner;

import java.util.List;

/**
 * Owners of pets. Braces in javadoc: { }.
 */
@RestController
@RequestMapping("/api/owners")
public class OwnerController {

    private final OwnerRepository owners;

    public OwnerController(OwnerRepository owners) {
        this.owners = owners;
    }

    /** All owners, newest first. */
    @GetMapping
    public List<Owner> list() {
        return owners.findAll();
    }

    record Summary(long id, String name) {
    }
}
