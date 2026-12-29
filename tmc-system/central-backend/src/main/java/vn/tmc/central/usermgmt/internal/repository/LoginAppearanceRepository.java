package vn.tmc.central.usermgmt.internal.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import vn.tmc.central.usermgmt.internal.model.LoginAppearance;

@Repository
public interface LoginAppearanceRepository extends JpaRepository<LoginAppearance, Integer> {}
