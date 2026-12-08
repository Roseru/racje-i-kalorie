<#import "template.ftl" as layout>
<@layout.registrationLayout displayMessage=true; section>
  <#if section == "header">${msg("calorieEmailProofTitle")}
  <#elseif section == "form">
    <form action="${url.loginAction}" method="post">
      <label for="code">${msg("calorieEmailProofCode")}</label>
      <input id="code" name="code" inputmode="numeric" pattern="[0-9]{8}" maxlength="8" autocomplete="one-time-code" required autofocus>
      <button type="submit">${msg("calorieEmailProofConfirm")}</button>
    </form>
    <p><a href="${url.loginUrl}">${msg("backToLogin")}</a></p>
  </#if>
</@layout.registrationLayout>
